package com.okexalpha.service.strategy.health;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.health.CoinProfileService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 官方合约马丁机器人的本地账本与生命周期对账。
 *
 * <p>为什么必须有这一层：官方机器人是黑盒——本地 create 拿到 algoId 之后再也没有本地记录，
 * 于是健康度无法回答「这台机器人当初按什么参数建的」「它现在还在不在」「它的参数是不是被改过」。
 * 三个问题分别对应三类真实风险：参数漂移（被改成了过密的层距）、机器人消失（停了但本地以为在跑）、
 * 孤儿机器人（网页手工建的一台从未被体检）。所以这里做两件事：</p>
 *
 * <ol>
 *   <li><b>建仓即落库</b>：{@link #create} 包住 {@link MartingaleBotService#create}，拿到 algoId 立刻登记参数快照；
 *       这条路径不改 MartingaleBotService 的构造器（它有 2 处测试构造点），也不去动 Autopilot 的内部流程。</li>
 *   <li><b>定期对账</b>：拉官方 ongoing 列表，逐台刷新 state；官方有本地没有的补登为 DISCOVERED；
 *       本地有官方没有的记为「疑似消失」，连续消失超过 {@link #CLOSE_GRACE_MS} 才真正关账。</li>
 * </ol>
 *
 * <p>「疑似消失」故意分成两档：{@link #missingSince()} 在消失满 {@link #VANISH_ALERT_MS}（15 分钟）时
 * 就能被 DCA_VANISHED 规则看到并告警，但要连续消失满 {@link #CLOSE_GRACE_MS}（30 分钟）才 markClosed。
 * 先报警、后关账，避免「官方接口抖动一轮 → 本地把这台机器人判死 → 之后再也不体检它」这种自我实现的误杀。</p>
 */
@Service
public class DcaBotService {

    private static final Logger log = LoggerFactory.getLogger(DcaBotService.class);

    /** 对账轮询间隔默认值（properties 可用 okx.strategy.health.dca-reconcile-interval-ms 覆盖）。 */
    public static final long RECONCILE_INTERVAL_MS = 300_000L;

    /** 连续消失多久开始告警（DCA_VANISHED 的观察阈值）。 */
    public static final long VANISH_ALERT_MS = 15 * 60_000L;

    /** 连续消失多久才真正关账（必须明显大于告警阈值）。 */
    public static final long CLOSE_GRACE_MS = 30 * 60_000L;

    private final MartingaleBotService botService;
    private final DcaBotRepository repository;
    private final CoinProfileService coinProfileService;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /** algoId → 首次发现它在官方列表里缺失的时刻。只在内存里，重启清零（重启后重新计时是正确行为）。 */
    private final Map<String, Long> missingSinceMs = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public DcaBotService(MartingaleBotService botService, DcaBotRepository repository,
            CoinProfileService coinProfileService, OkxProperties properties, ObjectMapper objectMapper) {
        this(botService, repository, coinProfileService, properties, objectMapper, Clock.systemUTC());
    }

    DcaBotService(MartingaleBotService botService, DcaBotRepository repository, CoinProfileService coinProfileService,
            OkxProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.botService = botService;
        this.repository = repository;
        this.coinProfileService = coinProfileService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ 建仓落库

    /**
     * 创建官方马丁机器人并登记到本地账本（推荐走这个入口，而不是直接调 botService.create）。
     *
     * <p>登记失败只告警不抛：机器人在交易所那边已经建好了、保证金也已经占了，
     * 此时因为「本地记账失败」把整个调用报错，会让调用方误以为没建成功而重复建仓。</p>
     */
    public Map<String, Object> create(String instId, Long strategyId, Double initOrdAmtOverride) {
        Map<String, Object> result = botService.create(instId, strategyId, initOrdAmtOverride);
        String algoId = asText(result.get("algoId"));
        if (algoId.isBlank()) {
            log.warn("马丁机器人创建成功但响应里没有 algoId，无法登记本地账本 instId={} result={}", instId, result);
            return result;
        }
        try {
            registerCreate(instId, algoId, result, clock.millis());
        } catch (RuntimeException ex) {
            log.warn("马丁机器人已创建但本地登记失败 algoId={} instId={}：{}", algoId, instId, ex.toString());
        }
        return result;
    }

    /** 把一次创建结果登记进 okx_dca_bot（参数快照 + 投入金额 + 当时的画像版本）。 */
    public void registerCreate(String instId, String algoId, Map<String, Object> createResult, long nowMs) {
        Map<String, Object> params = mapOf(createResult == null ? null : createResult.get("params"));
        String snapshot = toJson(params);
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC);
        Integer profileVersion = null;
        try {
            profileVersion = coinProfileService.latest(instId).map(CoinProfile::profileVersion).orElse(null);
        } catch (RuntimeException ex) {
            log.warn("登记马丁机器人时读画像失败 instId={}：{}", instId, ex.toString());
        }
        DcaBotRow row = new DcaBotRow(algoId, instId, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA,
                asText(params.get("direction")), DcaBotRow.STATE_RUNNING, now, snapshot, 1,
                numberOrNull(createResult == null ? null : createResult.get("investmentUsd")),
                numberOrNull(createResult == null ? null : createResult.get("notionalUsd")),
                profileVersion, nowMs, now, now, null, null, DcaBotRow.SOURCE_CREATE);
        repository.upsertCreate(row);
        log.info("已登记官方马丁机器人 algoId={} instId={} 参数快照={}", algoId, instId, snapshot);
    }

    // ------------------------------------------------------------------ 对账

    @Scheduled(fixedDelayString = "${okx.strategy.health.dca-reconcile-interval-ms:300000}",
            initialDelayString = "70000")
    public void scheduledReconcile() {
        if (!properties.strategy().enabled()) {
            return;
        }
        try {
            ReconcileResult result = reconcile();
            if (result.skipped()) {
                return;
            }
            if (result.discovered() > 0 || result.closed() > 0) {
                log.info("马丁机器人对账：官方 {}台，刷新 {}，新发现 {}，关账 {}，疑似消失 {}",
                        result.seen(), result.updated(), result.discovered(), result.closed(),
                        result.vanished().size());
            }
        } catch (RuntimeException ex) {
            log.warn("马丁机器人对账失败（下一轮重试）：{}", ex.toString());
        }
    }

    /**
     * 执行一轮对账。网络类异常不吞：由调用方（定时任务）决定降级方式，测试也好断言。
     *
     * @return 本轮对账结果；官方接口不可用时 {@link ReconcileResult#skipped()} 为 true
     */
    public ReconcileResult reconcile() {
        long startedAt = clock.millis();
        List<JsonNode> ongoing;
        try {
            ongoing = botService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA);
        } catch (RuntimeException ex) {
            // 拿不到官方列表时绝不能据此判定「全都消失了」——那会把整个账本一次清空。
            log.warn("拉取官方马丁机器人列表失败，本轮对账跳过：{}", ex.toString());
            return new ReconcileResult(true, 0, 0, 0, 0, List.of(), clock.millis() - startedAt);
        }
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.ofEpochMilli(startedAt), ZoneOffset.UTC);
        Map<String, JsonNode> seen = new LinkedHashMap<>();
        for (JsonNode node : ongoing) {
            String algoId = node.path("algoId").asString("");
            if (!algoId.isBlank()) {
                seen.put(algoId, node);
            }
        }
        int updated = 0;
        int discovered = 0;
        for (Map.Entry<String, JsonNode> entry : seen.entrySet()) {
            String algoId = entry.getKey();
            JsonNode node = entry.getValue();
            String instId = node.path("instId").asString("");
            String state = node.path("state").asString("");
            String side = node.path("direction").asString(null);
            missingSinceMs.remove(algoId);
            int rows = instId.isBlank() ? 0 : repository.touch(algoId, instId, blankToNull(state), now);
            if (rows > 0) {
                updated++;
            } else {
                repository.upsertDiscovered(algoId, instId, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA,
                        blankToNull(side), blankToNull(state), longOrNull(node.path("createTime")), now);
                discovered++;
            }
        }
        List<String> vanished = new ArrayList<>();
        int closed = 0;
        for (DcaBotRow bot : repository.liveBots()) {
            if (seen.containsKey(bot.algoId())) {
                continue;
            }
            long firstMissing = missingSinceMs.computeIfAbsent(bot.algoId(), id -> startedAt);
            long missingMs = startedAt - firstMissing;
            vanished.add(bot.algoId());
            if (missingMs >= CLOSE_GRACE_MS) {
                repository.markClosed(bot.algoId(), "MISSING_IN_ONGOING", now);
                missingSinceMs.remove(bot.algoId());
                closed++;
                log.warn("马丁机器人连续 {} 分钟未出现在官方列表，本地关账 algoId={} instId={}",
                        missingMs / 60_000L, bot.algoId(), bot.instId());
            }
        }
        return new ReconcileResult(false, seen.size(), updated, discovered, closed, List.copyOf(vanished),
                clock.millis() - startedAt);
    }

    /** 本轮对账结果。 */
    public record ReconcileResult(boolean skipped, int seen, int updated, int discovered, int closed,
            List<String> vanished, long durationMs) {
    }

    // ------------------------------------------------------------------ 查询

    /** 本地仍认为是活的全部机器人。 */
    public List<DcaBotRow> liveBots() {
        return repository.liveBots();
    }

    /** 某合约上本地仍认为是活的机器人。 */
    public List<DcaBotRow> liveBots(String instId) {
        return repository.liveBots(instId);
    }

    /** 按 algoId 取一行（含已关账）。 */
    public Optional<DcaBotRow> find(String algoId) {
        return Optional.ofNullable(algoId == null ? null : repository.find(algoId));
    }

    /** 某合约的机器人历史（含已关账）。 */
    public List<DcaBotRow> history(String instId, int limit) {
        return repository.history(instId, limit);
    }

    /** 当前被观测到「在官方列表里缺失」的机器人，值为首次缺失的时刻（epoch ms）。 */
    public Map<String, Long> missingSince() {
        return Map.copyOf(missingSinceMs);
    }

    /** 该机器人是否已连续缺失超过告警阈值（供 DCA_VANISHED 规则判定，不含任何 DB 写入）。 */
    public boolean vanishedBeyondAlert(String algoId) {
        Long since = missingSinceMs.get(algoId);
        return since != null && clock.millis() - since >= VANISH_ALERT_MS;
    }

    /** 所有「已连续缺失超过告警阈值」的机器人（一次遍历，规则层用它批量判定）。 */
    public Set<String> vanishedBeyondAlertIds() {
        long nowMs = clock.millis();
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, Long> entry : missingSinceMs.entrySet()) {
            if (nowMs - entry.getValue() >= VANISH_ALERT_MS) {
                out.add(entry.getKey());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 工具

    private String toJson(Map<String, Object> params) {
        try {
            return objectMapper.writeValueAsString(params);
        } catch (RuntimeException ex) {
            log.warn("马丁机器人参数快照序列化失败，改用空快照：{}", ex.toString());
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static String asText(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Double numberOrNull(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long longOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String raw = node.asString("");
        if (raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}