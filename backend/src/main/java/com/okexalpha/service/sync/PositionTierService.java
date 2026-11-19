package com.okexalpha.service.sync;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.repository.InstrumentRepository;
import com.okexalpha.repository.PositionTierRepository;
import com.okexalpha.repository.PositionTierRepository.TierRow;

import tools.jackson.databind.JsonNode;

/**
 * <p>仓位档位的落地与查询：把 /public/position-tiers 的阶梯 MMR 存进 okx_position_tier，
 * 交易/风控侧按「实际张数」查真实维持保证金率。</p>
 *
 * <p>响应形状：2026-11-19 实测 data 是「每档一行」的扁平数组
 * （instFamily / uly / tier=档号 / minSz / maxSz / mmr / imr / maxLever / baseMaxLoan /
 * quoteMaxLoan / optMgnFactor），文档里画的 `[{instFamily, instType, tier:[{...}]}]` 嵌套形态
 * 一并兼容——解析按「tier 是不是数组」分流，两种形状都吃。</p>
 *
 * <p>失败口径：单个 family 打上游失败只记 warn，不影响其它 family（一个族的上游 5xx 不该让整批
 * 档位停在旧值上）；上游返回空档位时保留旧数据且不计成功（空响应通常是限流/瞬时故障，不是真下线）。</p>
 */
@Service
public class PositionTierService {

    private static final Logger log = LoggerFactory.getLogger(PositionTierService.class);

    /** 交易日与 cron 都按交易所主时区口径（资金费率 00:00/08:00/16:00 UTC 结算）。 */
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final String SWAP_SUFFIX = "-SWAP";
    private static final String INST_TYPE_SWAP = "SWAP";
    private static final String SKIPPED_ALREADY_RAN = "already-ran";
    private static final String SKIPPED_RUNNING = "running";
    private static final String SKIPPED_DISABLED = "disabled";

    private final OkxApiClient client;
    private final PositionTierRepository repository;
    private final InstrumentRepository instrumentRepository;
    private final boolean enabled;
    private final LongSupplier nowMs;

    private final AtomicBoolean running = new AtomicBoolean();

    /** 最近一次成功提交的交易日（Asia/Shanghai）；同日重复触发直接跳过。 */
    private volatile LocalDate lastRunDate;
    private volatile Long lastRunAtMs;
    private volatile String lastNote = "尚未运行";

    @Autowired
    public PositionTierService(OkxApiClient client, PositionTierRepository repository,
            InstrumentRepository instrumentRepository,
            @Value("${okx.sync.position-tiers.enabled:true}") boolean enabled) {
        this(client, repository, instrumentRepository, enabled, System::currentTimeMillis);
    }

    /** 测试用：可注入时钟，避免依赖真实时间。 */
    PositionTierService(OkxApiClient client, PositionTierRepository repository,
            InstrumentRepository instrumentRepository, boolean enabled, LongSupplier nowMs) {
        this.client = client;
        this.repository = repository;
        this.instrumentRepository = instrumentRepository;
        this.enabled = enabled;
        this.nowMs = nowMs;
    }

    /**
     * 调度入口：默认 09:25 Asia/Shanghai（在每日数据保鲜 08:05 之后，先有合约清单再刷档位）。
     * 异常只落 lastNote，绝不抛给调度器。
     */
    @Scheduled(cron = "${okx.sync.position-tiers.cron:0 25 9 * * *}", zone = "Asia/Shanghai")
    public void scheduledRun() {
        if (!enabled) {
            return;
        }
        try {
            runOnce(false);
        } catch (RuntimeException ex) {
            lastRunAtMs = nowMs.getAsLong();
            lastNote = "仓位档位刷新失败：" + ex.getMessage();
            log.warn("仓位档位刷新失败：{}", ex.toString());
        }
    }

    /**
     * 刷新给定的品种族列表，返回成功落库的 family 数。
     *
     * <p>入参可以是 instId（BTC-USDT-SWAP）也可以是 family（BTC-USDT），统一按去掉 -SWAP 的规则归一。
     * 单个 family 失败只记 warn 并继续。</p>
     */
    public int refresh(List<String> instFamilies) {
        if (instFamilies == null || instFamilies.isEmpty()) {
            return 0;
        }
        int refreshed = 0;
        for (String raw : instFamilies) {
            String family = toFamily(raw);
            if (family == null || family.isBlank()) {
                continue;
            }
            try {
                List<TierRow> rows = parseTiers(client.getPositionTiers(INST_TYPE_SWAP, family));
                if (rows.isEmpty()) {
                    log.warn("仓位档位：{} 上游返回空档位，保留已有数据", family);
                    continue;
                }
                repository.replaceFamily(family, INST_TYPE_SWAP, rows);
                refreshed++;
            } catch (RuntimeException ex) {
                log.warn("仓位档位：{} 刷新失败：{}", family, ex.toString());
            }
        }
        return refreshed;
    }

    /**
     * 查某 instId 在给定张数下的 MMR。
     *
     * @return empty = 库里没有该族档位或张数未命中区间，调用方自己兜默认值
     */
    public OptionalDouble mmrFor(String instId, double contracts) {
        String family = toFamily(instId);
        if (family == null || family.isBlank()) {
            return OptionalDouble.empty();
        }
        return repository.findMmr(family, contracts);
    }

    /** 手动/显式列表刷新：只刷这些族，且不占用当日定时轮次的幂等位。 */
    public synchronized RefreshResult refreshFamilies(List<String> instFamilies) {
        List<String> families = instFamilies == null ? List.of() : instFamilies;
        int refreshed = refresh(families);
        lastRunAtMs = nowMs.getAsLong();
        lastNote = "显式刷新 " + refreshed + "/" + families.size() + " 个族";
        log.info("仓位档位：{}", lastNote);
        return new RefreshResult(true, null, refreshed, families.size());
    }

    /**
     * 跑一轮：刷新 okx_instrument 里 state='live' 且 inst_type='SWAP' 的全部去重 instFamily。
     *
     * @param force true = 忽略「今日已跑」的幂等判断（手动冒烟用）
     */
    public synchronized RefreshResult runOnce(boolean force) {
        long now = nowMs.getAsLong();
        LocalDate today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate();
        if (!enabled) {
            return new RefreshResult(false, SKIPPED_DISABLED, 0, 0);
        }
        if (!running.compareAndSet(false, true)) {
            return new RefreshResult(false, SKIPPED_RUNNING, 0, 0);
        }
        try {
            if (!force && today.equals(lastRunDate)) {
                return new RefreshResult(false, SKIPPED_ALREADY_RAN, 0, 0);
            }
            List<String> families = instrumentRepository.distinctLiveSwapFamilies();
            int requested = families == null ? 0 : families.size();
            int refreshed = refresh(families);
            if (refreshed > 0) {
                lastRunDate = today;
            }
            lastRunAtMs = now;
            lastNote = "刷新 " + refreshed + "/" + requested + " 个族";
            log.info("仓位档位：{}", lastNote);
            return new RefreshResult(true, null, refreshed, requested);
        } finally {
            running.set(false);
        }
    }

    /** 状态（GET /api/v1/sync/position-tiers 用；只读库内聚合，不打上游）。 */
    public Status status() {
        return new Status(repository.countFamilies(),
                repository.lastRefreshedAll().map(LocalDateTime::toString).orElse(null),
                repository.countRows());
    }

    /** 一轮的结果；ran=false 时 skippedReason 说明原因（disabled / running / already-ran）。 */
    public record RefreshResult(boolean ran, String skippedReason, int refreshed, int requested) {
    }

    /** 落库现状：族数、最近刷新时间、总行数。 */
    public record Status(int families, String lastRefreshed, long totalRows) {
    }

    // ---------------------------------------------------------------- parsing

    /**
     * 把上游 data 解析成档位行。两种形状都吃：
     * <ul>
     *   <li>扁平：每个节点就是一档，tier 是档号（字符串）；</li>
     *   <li>嵌套：节点有 tier 数组，内层没有档号时按 minSz 升序补 1..n。</li>
     * </ul>
     */
    List<TierRow> parseTiers(List<JsonNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<TierRow> rows = new ArrayList<>();
        int flatFallback = 1;
        for (JsonNode node : nodes) {
            if (node == null) {
                continue;
            }
            JsonNode tierNode = node.get("tier");
            if (tierNode != null && tierNode.isArray()) {
                int nestedFallback = 1;
                for (JsonNode inner : tierNode) {
                    if (inner == null) {
                        continue;
                    }
                    rows.add(toRow(tierNo(inner, nestedFallback), inner));
                    nestedFallback++;
                }
            } else {
                rows.add(toRow(tierNo(node, flatFallback), node));
                flatFallback++;
            }
        }
        rows.sort(Comparator.comparingInt(TierRow::tierNo));
        return rows;
    }

    /** 档号：优先用上游给的 tier（10 档 DOGE 也是连续整数），缺失或非数字时用遍历序号兜底。 */
    private static int tierNo(JsonNode node, int fallback) {
        JsonNode tier = node.get("tier");
        if (tier != null && !tier.isNull()) {
            String text = tier.asText();
            if (text != null && !text.isBlank()) {
                try {
                    return Integer.parseInt(text.trim());
                } catch (NumberFormatException ex) {
                    // 落到 fallback
                }
            }
        }
        return fallback;
    }

    private static TierRow toRow(int tierNo, JsonNode node) {
        return new TierRow(tierNo, number(node, "minSz"), number(node, "maxSz"), number(node, "mmr"),
                number(node, "imr"), number(node, "maxLever"));
    }

    /** 上游数值都是字符串，且部分字段会是空串（如某些族的 maxLever）——空串/非数字一律落 NULL。 */
    private static Double number(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(text.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** instId = BTC-USDT-SWAP → family = BTC-USDT；不以 -SWAP 结尾时原样当 family。 */
    static String toFamily(String instId) {
        if (instId == null) {
            return null;
        }
        String trimmed = instId.trim();
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        return trimmed.endsWith(SWAP_SUFFIX) ? trimmed.substring(0, trimmed.length() - SWAP_SUFFIX.length()) : trimmed;
    }
}
