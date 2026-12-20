package com.okexalpha.service.strategy.health;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.HealthVerdictRow;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.HealthVerdictRepository.AccuracyCounts;
import com.okexalpha.strategy.health.DataQuality;
import com.okexalpha.strategy.health.HealthAction;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthRule;
import com.okexalpha.strategy.health.HealthRules;
import com.okexalpha.strategy.health.CoinProfileService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 健康度只读查询：把跨轮状态、画像、判定流水拼成前端能直接画的结构。
 *
 * <p>这里刻意不提供任何「综合健康分」。分数是这套设计最想避免的东西：一旦有了分数，人就会
 * 盯分数而不是盯风险，而分数把「强平还有 3%」和「点差放大 5 倍」压成同一个数字之后，
 * 两种完全不同、需要完全不同的处置方式就再也分不开了。所以页面只呈现三样东西：
 * 每个对象的<strong>级别</strong>、命中的<strong>标签</strong>、以及每条规则的<strong>证据</strong>。</p>
 *
 * <p>每个对象都带 {@code dataQuality} 与 {@code thresholdSource}：结论是基于「这个币自己的历史」
 * 算出来的，还是退了同类/全局的兜底阈值。同一句「WARN」，可信度不同，处置就不同——
 * 藏起来的话，人只能一律当真或一律当假的。</p>
 */
@Service
public class HealthQueryService {

    private static final int RECENT_VERDICTS = 12;

    private final HealthStateRepository stateRepository;
    private final HealthVerdictRepository verdictRepository;
    private final DcaBotRepository dcaBotRepository;
    private final CoinProfileService coinProfileService;
    private final HealthRunService healthRunService;
    private final ObjectMapper objectMapper;
    private final long intervalMs;

    public HealthQueryService(HealthStateRepository stateRepository, HealthVerdictRepository verdictRepository,
            DcaBotRepository dcaBotRepository, CoinProfileService coinProfileService,
            HealthRunService healthRunService, ObjectMapper objectMapper,
            @Value("${okx.strategy.health.interval-ms:60000}") long intervalMs) {
        this.stateRepository = stateRepository;
        this.verdictRepository = verdictRepository;
        this.dcaBotRepository = dcaBotRepository;
        this.coinProfileService = coinProfileService;
        this.healthRunService = healthRunService;
        this.objectMapper = objectMapper;
        this.intervalMs = intervalMs;
    }

    /** 一条规则的当前状态，前端直接渲染成一行。 */
    public record RuleView(String rule, String title, String tag, String level, String prevLevel,
            int confirmationCount, int releaseCount, boolean blocking, String nextAction, boolean pinned,
            OffsetDateTime pinnedUntil, String pinnedBy, OffsetDateTime lastSeenAt, JsonNode metric) {
    }

    /** 一个对象的整体视图（币 / 机器人 / 组合 / 系统）。 */
    public record ObjectView(String objectKind, String objectId, String worstLevel, List<String> tags,
            List<RuleView> rules, Map<String, Object> profile, Map<String, Object> bot,
            List<Map<String, Object>> recentVerdicts, OffsetDateTime lastCheckedAt, String note) {
    }

    /** 规则元数据目录（前端从它渲染规则名，不再自己硬编码）。 */
    public List<Map<String, Object>> ruleCatalog() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (HealthRule rule : HealthRules.all()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rule.id());
            row.put("objectKind", rule.objectKind());
            row.put("tag", rule.tag());
            row.put("title", rule.title());
            row.put("description", rule.description());
            row.put("defaultAction", rule.defaultAction());
            row.put("blocking", rule.blocking());
            row.put("immediate", rule.immediate());
            out.add(row);
        }
        return out;
    }

    /** 所有有状态记录的币（含已回升到 OK 的，仍需展示以证明「检查过」）。 */
    public List<ObjectView> coins() {
        return coins("all");
    }

    /** scope=active 只返回当前真实持仓的币；默认 all 保留旧行为。 */
    public List<ObjectView> coins(String scope) {
        Set<String> active = scope != null && "active".equalsIgnoreCase(scope.trim())
                ? healthRunService.activeCoinIds() : null;
        Map<String, ObjectView> byInst = new LinkedHashMap<>();
        for (HealthStateRow state : stateRepository.findByKind(HealthObjectKind.COIN)) {
            if (active != null && !active.contains(state.objectId())) {
                continue;
            }
            byInst.putIfAbsent(state.objectId(), null);
        }
        // 有画像但还没有任何结论的币也要出现：否则「漏检」在页面上表现为「无事发生」。
        for (String instId : coinProfileService.latestAll(new ArrayList<>(byInst.keySet())).keySet()) {
            if (active != null && !active.contains(instId)) {
                continue;
            }
            byInst.putIfAbsent(instId, null);
        }
        List<ObjectView> out = new ArrayList<>();
        for (String instId : byInst.keySet()) {
            out.add(coin(instId));
        }
        out.sort(Comparator.comparingInt((ObjectView v) -> -HealthLevel.severity(v.worstLevel()))
                .thenComparing(ObjectView::objectId));
        return out;
    }

    /** 单个币的完整视图。 */
    public ObjectView coin(String instId) {
        List<HealthStateRow> states = stateRepository.forObject(HealthObjectKind.COIN, instId);
        CoinProfile profile = coinProfileService.latest(instId).orElse(null);
        Map<String, Object> profileView = profileView(profile);
        String note = profile == null
                ? "该币还没有画像：波动/流动性阈值缺失，相关规则只能给出 UNKNOWN"
                : CoinProfile.SOURCE_SELF.equals(profile.thresholdSource())
                        ? "阈值来自该币自身 30 天样本"
                        : "样本不足，阈值退化为 " + profile.thresholdSource() + " 兜底";
        return new ObjectView(HealthObjectKind.COIN, instId, worstOf(states), tagsOf(states),
                ruleViews(states), profileView, null,
                recentVerdicts(HealthObjectKind.COIN, instId), lastChecked(states), note);
    }

    /** 所有在册的机器人（含已收尾的，便于对账）。 */
    public List<ObjectView> bots() {
        List<ObjectView> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (DcaBotRow bot : dcaBotRepository.liveBots()) {
            seen.add(bot.algoId());
            out.add(bot(bot.algoId()));
        }
        for (HealthStateRow state : stateRepository.findByKind(HealthObjectKind.BOT)) {
            if (seen.add(state.objectId())) {
                out.add(bot(state.objectId()));
            }
        }
        out.sort(Comparator.comparingInt((ObjectView v) -> -HealthLevel.severity(v.worstLevel()))
                .thenComparing(ObjectView::objectId));
        return out;
    }

    /** 单个马丁机器人的完整视图。 */
    public ObjectView bot(String algoId) {
        DcaBotRow row = dcaBotRepository.find(algoId);
        List<HealthStateRow> states = stateRepository.forObject(HealthObjectKind.BOT, algoId);
        CoinProfile profile = row == null ? null : coinProfileService.latest(row.instId()).orElse(null);
        String note = row == null
                ? "本地登记里没有这个 algoId：可能是在 OKX 网页端直接创建的机器人，需要先对账发现"
                : "成交层数/强平投影见证据栏；判定不参与自动平仓";
        return new ObjectView(HealthObjectKind.BOT, algoId, worstOf(states), tagsOf(states),
                ruleViews(states), profileView(profile), botView(row),
                recentVerdicts(HealthObjectKind.BOT, algoId), lastChecked(states), note);
    }

    /** 组合层 + 系统层。 */
    public Map<String, Object> system() {
        Map<String, Object> body = new LinkedHashMap<>();
        List<ObjectView> objects = new ArrayList<>();
        body.put("portfolio", systemLayer(HealthObjectKind.PORTFOLIO, "ACCOUNT", objects));
        body.put("system", systemLayer(HealthObjectKind.SYSTEM, "SYSTEM", objects));
        body.put("objects", objects);
        body.put("lastRunAtMs", healthRunService.lastRunAtMs());
        body.put("serverTimeMs", System.currentTimeMillis());
        body.put("intervalMs", intervalMs);
        return body;
    }

    /** 判定流水（可按对象或规则过滤），带事后兑现结果。 */
    public List<Map<String, Object>> verdicts(String objectKind, String objectId, String rule, int limit) {
        int cap = Math.max(1, Math.min(limit, 500));
        List<HealthVerdictRow> rows;
        if (rule != null && !rule.isBlank()) {
            rows = verdictRepository.recentByRule(rule, cap);
        } else if (objectKind != null && !objectKind.isBlank() && objectId != null && !objectId.isBlank()) {
            rows = verdictRepository.recent(objectKind, objectId, cap);
        } else {
            // 无过滤时给「最近发生了什么」。不能用 pendingOutcome：那是回填任务的待办队列
            // （只含已过 24h 未回填的行），拿它当默认视图会让流水页在数据正常时永远空白。
            rows = verdictRepository.recentAll(cap);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (HealthVerdictRow row : rows) {
            out.add(verdictView(row));
        }
        return out;
    }

    /** 保留旧命中率；有效命中率只计 HIT 和 MISS。两种比率均为 0–1，分母为零时返回 null。 */
    public List<Map<String, Object>> accuracy(int days) {
        int window = Math.max(1, Math.min(days, 365));
        Map<String, AccuracyCounts> byRule = verdictRepository.accuracyByRule(window);
        List<Map<String, Object>> out = new ArrayList<>();
        for (HealthRule rule : HealthRules.all()) {
            AccuracyCounts counts = byRule.getOrDefault(rule.id(), AccuracyCounts.EMPTY);
            long hits = counts.hits();
            long total = counts.total();
            long validTotal = hits + counts.misses();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rule", rule.id());
            row.put("title", rule.title());
            row.put("tag", rule.tag());
            row.put("hits", hits);
            row.put("total", total);
            row.put("accuracy", total > 0 ? round((double) hits / total, 3) : null);
            row.put("misses", counts.misses());
            row.put("validTotal", validTotal);
            row.put("validHitRate", validTotal > 0 ? round((double) hits / validTotal, 3) : null);
            row.put("unknownCount", counts.unknownCount());
            row.put("notApplicableCount", counts.notApplicableCount());
            row.put("pendingCount", counts.pendingCount());
            out.add(row);
        }
        return out;
    }

    /** 触发一轮 V3 体检并返回统计。 */
    public HealthRunService.RunResult run() {
        return healthRunService.run();
    }

    /**
     * 人工静音：把某个对象的某条规则（或整个对象）压制到 WATCH 为止，直到 {@code until}。
     *
     * <p>为什么必须有人工入口：仲裁器只能根据历史判断「这次是不是真风险」，判断错了它自己不会知道。
     * 没有静音按钮，人的处置就只能是把体检整体关掉或改阈值——前者失去全部监控，后者影响所有币。</p>
     *
     * <p>为什么必须带过期时间：静音一旦永久，就等于悄悄删掉了这条规则。24 小时之后要么风险自己消失，
     * 要么它还在，那时必须重新出现在页面上。</p>
     *
     * @param rule 为 null 或空表示静音该对象下<strong>所有</strong>规则
     * @return 实际被静音的行数；对象下没有任何状态行时为 0（不代表出错，见 {@link #requireObject}）
     */
    public int pin(String objectKind, String objectId, String rule, int hours, String by) {
        if (hours <= 0) {
            throw new IllegalArgumentException("静音时长必须大于 0 小时");
        }
        String kind = requireKind(objectKind);
        requireObject(kind, objectId);
        OffsetDateTime until = OffsetDateTime.now(ZoneOffset.UTC).plusHours(hours);
        String operator = (by == null || by.isBlank()) ? "manual" : by.trim();
        if (rule == null || rule.isBlank()) {
            int pinned = 0;
            for (HealthStateRow state : stateRepository.forObject(kind, objectId)) {
                pinned += stateRepository.pin(kind, objectId, state.rule(), until, operator);
            }
            return pinned;
        }
        if (HealthRules.find(rule) == null) {
            throw new IllegalArgumentException("未知的规则 id：" + rule);
        }
        return stateRepository.pin(kind, objectId, rule, until, operator);
    }

    /** 取消静音：清掉该对象（或该规则）的过期时间。 */
    public int unpin(String objectKind, String objectId, String rule) {
        String kind = requireKind(objectKind);
        if (rule == null || rule.isBlank()) {
            int cleared = 0;
            for (HealthStateRow state : stateRepository.forObject(kind, objectId)) {
                cleared += stateRepository.pin(kind, objectId, state.rule(), null, null);
            }
            return cleared;
        }
        if (HealthRules.find(rule) == null) {
            throw new IllegalArgumentException("未知的规则 id：" + rule);
        }
        return stateRepository.pin(kind, objectId, rule, null, null);
    }

    /** 对象种类必须是已知的四种之一，否则前端一个拼写错误会静默写进一张空表。 */
    private static String requireKind(String objectKind) {
        String kind = objectKind == null ? "" : objectKind.trim().toUpperCase(Locale.ROOT);
        if (!HealthObjectKind.COIN.equals(kind) && !HealthObjectKind.BOT.equals(kind)
                && !HealthObjectKind.PORTFOLIO.equals(kind) && !HealthObjectKind.SYSTEM.equals(kind)) {
            throw new IllegalArgumentException("未知的对象种类：" + objectKind);
        }
        return kind;
    }

    /** 币和机器人必须是真实存在的对象；组合/系统是单例，不需要存在性校验。 */
    private void requireObject(String kind, String objectId) {
        if (objectId == null || objectId.isBlank()) {
            throw new IllegalArgumentException("缺少对象 id");
        }
        if (HealthObjectKind.COIN.equals(kind) && coinProfileService.latest(objectId).isEmpty()
                && stateRepository.forObject(kind, objectId).isEmpty()) {
            throw new NotFoundException("没有这个币的画像或体检记录：" + objectId);
        }
        if (HealthObjectKind.BOT.equals(kind) && dcaBotRepository.find(objectId) == null
                && stateRepository.forObject(kind, objectId).isEmpty()) {
            throw new NotFoundException("没有这个机器人的记录：" + objectId);
        }
    }

    /** 兼容旧的固定 ID 视图；总览只列真实对象，整层无记录才展示未检占位。 */
    private ObjectView systemLayer(String kind, String legacyId, List<ObjectView> objects) {
        Map<String, List<HealthStateRow>> byId = new TreeMap<>();
        List<HealthStateRow> rows = stateRepository.findByKind(kind);
        // 只展示最近一轮体检写下的状态：旧轮次里的影子组合敞口等对象不会再被清理，
        // 若一并返回，实盘口径的 /system 仍会混入过期影子对象（例如旧的 CAP 敞口）。
        OffsetDateTime latestBatch = null;
        for (HealthStateRow row : rows) {
            OffsetDateTime seen = row.lastSeenAt();
            if (seen != null && (latestBatch == null || seen.isAfter(latestBatch))) {
                latestBatch = seen;
            }
        }
        for (HealthStateRow row : rows) {
            if (latestBatch != null && (row.lastSeenAt() == null || !latestBatch.isEqual(row.lastSeenAt()))) {
                continue;
            }
            byId.computeIfAbsent(row.objectId(), key -> new ArrayList<>()).add(row);
        }
        byId.putIfAbsent(legacyId, List.of());
        Map<String, List<Map<String, Object>>> history = new LinkedHashMap<>();
        for (HealthVerdictRow row : verdictRepository.recentForObjects(kind, byId.keySet(), RECENT_VERDICTS)) {
            history.computeIfAbsent(row.objectId(), key -> new ArrayList<>()).add(verdictView(row));
        }

        ObjectView legacy = null;
        for (var entry : byId.entrySet()) {
            String id = entry.getKey();
            List<HealthStateRow> states = entry.getValue();
            ObjectView view = new ObjectView(kind, id, worstOf(states), tagsOf(states), ruleViews(states),
                    null, null, history.getOrDefault(id, List.of()), lastChecked(states), null);
            if (id.equals(legacyId)) {
                legacy = view;
            }
            if (!states.isEmpty() || byId.size() == 1) {
                objects.add(view);
            }
        }
        return legacy;
    }

    private List<RuleView> ruleViews(List<HealthStateRow> states) {
        List<RuleView> out = new ArrayList<>();
        if (states == null) {
            return out;
        }
        for (HealthStateRow state : states) {
            HealthRule rule = HealthRules.find(state.rule());
            String level = state.level();
            String action = action(level, rule);
            out.add(new RuleView(state.rule(), rule == null ? state.rule() : rule.title(),
                    rule == null ? "OTHER" : rule.tag(), level, state.prevLevel(), state.confirmationCount(),
                    state.releaseCount(), rule != null && rule.blocking(), action, state.pinned(nowMs()),
                    state.pinnedUntil(), state.pinnedBy(), state.lastSeenAt(), parse(state.metricJson())));
        }
        out.sort(Comparator.comparingInt((RuleView v) -> -HealthLevel.severity(v.level()))
                .thenComparing(RuleView::rule));
        return out;
    }

    /** 级别到建议动作：只有 CRITICAL 才谈得上处置，其余一律只通知。 */
    private static String action(String level, HealthRule rule) {
        if (!HealthLevel.blocksTrading(level)) {
            return HealthAction.NOTIFY;
        }
        return rule == null ? HealthAction.NOTIFY : rule.defaultAction();
    }

    private static String worstOf(List<HealthStateRow> states) {
        String worst = HealthLevel.OK;
        if (states == null) {
            return worst;
        }
        for (HealthStateRow state : states) {
            worst = HealthLevel.max(worst, state.level());
        }
        return worst;
    }

    private static List<String> tagsOf(List<HealthStateRow> states) {
        Set<String> tags = new LinkedHashSet<>();
        if (states == null) {
            return new ArrayList<>(tags);
        }
        for (HealthStateRow state : states) {
            if (!HealthLevel.actionable(state.level())) {
                continue;
            }
            HealthRule rule = HealthRules.find(state.rule());
            tags.add(rule == null ? "OTHER" : rule.tag());
        }
        return new ArrayList<>(tags);
    }

    private static OffsetDateTime lastChecked(List<HealthStateRow> states) {
        OffsetDateTime latest = null;
        if (states == null) {
            return null;
        }
        for (HealthStateRow state : states) {
            if (state.lastSeenAt() == null) {
                continue;
            }
            if (latest == null || state.lastSeenAt().isAfter(latest)) {
                latest = state.lastSeenAt();
            }
        }
        return latest;
    }

    private Map<String, Object> profileView(CoinProfile p) {
        if (p == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instId", p.instId());
        out.put("profileVersion", p.profileVersion());
        out.put("computedAt", p.computedAt());
        out.put("sigma1hPct", p.sigma1hPct());
        out.put("sigmaPctl30d", p.sigmaPctl30d());
        out.put("volRegime", p.volRegime());
        out.put("er30m", p.er30m());
        out.put("er4h", p.er4h());
        out.put("spreadBpsMed", p.spreadBpsMed());
        out.put("spreadBpsP99", p.spreadBpsP99());
        out.put("turnoverUsd24h", p.turnoverUsd24h());
        out.put("liqTier", p.liqTier());
        out.put("depthRatio", p.depthRatio());
        out.put("exitImpactBps", p.exitImpactBps());
        out.put("fundingPctl95", p.fundingPctl95());
        out.put("sampleDays", p.sampleDays());
        out.put("thresholdSource", p.thresholdSource());
        out.put("insufficient", p.insufficient());
        out.put("quality", p.quality());
        out.put("maxLever", p.maxLever());
        out.put("minSz", p.minSz());
        out.put("ctVal", p.ctVal());
        out.put("exposureLimit", round(p.coinExposureLimit(), 4));
        out.put("currentSpreadBps", coinProfileService.currentSpreadBps(p.instId()));
        return out;
    }

    private Map<String, Object> botView(DcaBotRow row) {
        if (row == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("algoId", row.algoId());
        out.put("instId", row.instId());
        out.put("side", row.side());
        out.put("state", row.state());
        out.put("stateSince", row.stateSince());
        out.put("investmentUsd", row.investmentUsd());
        out.put("notionalUsd", row.notionalUsd());
        out.put("paramsVersion", row.paramsVersion());
        out.put("params", parse(row.paramsSnapshot()));
        out.put("createdAtMs", row.createdAtMs());
        out.put("lastSeenAt", row.lastSeenAt());
        out.put("closedAt", row.closedAt());
        out.put("stopReason", row.stopReason());
        out.put("source", row.source());
        out.put("live", row.live());
        out.put("holdsPosition", row.holdsPosition());
        return out;
    }

    private List<Map<String, Object>> recentVerdicts(String kind, String id) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (HealthVerdictRow row : verdictRepository.recent(kind, id, RECENT_VERDICTS)) {
            out.add(verdictView(row));
        }
        return out;
    }

    private static Map<String, Object> verdictView(HealthVerdictRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("checkedAt", row.checkedAt());
        out.put("objectKind", row.objectKind());
        out.put("objectId", row.objectId());
        out.put("rule", row.rule());
        out.put("level", row.level());
        out.put("blocking", row.blocking());
        out.put("kValue", row.kValue());
        out.put("pValue", row.pValue());
        out.put("profileVersion", row.profileVersion());
        out.put("botParamsVersion", row.botParamsVersion());
        out.put("dataQuality", row.dataQuality());
        out.put("message", row.message());
        out.put("actionTaken", row.actionTaken());
        out.put("outcome1h", row.outcome1h());
        out.put("outcome4h", row.outcome4h());
        out.put("outcome24h", row.outcome24h());
        return out;
    }

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static double round(double value, int digits) {
        if (!Double.isFinite(value)) {
            return value;
        }
        double factor = Math.pow(10d, digits);
        return Math.round(value * factor) / factor;
    }

    /** 供运维排查：当前参考时刻（便于对照 lastSeenAt 判断是否停摆）。 */
    static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    /** 数据可信度的中文说明，前端 tooltip 用。 */
    public static String describeQuality(String quality) {
        if (DataQuality.GOOD.equals(quality)) {
            return "数据完整，结论可原样生效";
        }
        if (DataQuality.DELAYED.equals(quality)) {
            return "数据滞后，最高只到 WATCH";
        }
        if (DataQuality.PARTIAL.equals(quality)) {
            return "部分输入缺失，最高只到 WARN 且不阻断交易";
        }
        if (DataQuality.CONFLICT.equals(quality)) {
            return "来源互相矛盾，只通知不处置";
        }
        return "数据不可用，只能给出 UNKNOWN";
    }

    /** 供前端显示「数据不足」提示。 */
    static String fmt(double value) {
        if (!Double.isFinite(value)) {
            return "—";
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
