package com.okexalpha.service.strategy.health;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthVerdictRow;
import com.okexalpha.domain.KlineRow;
import com.okexalpha.domain.KlineType;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 判定的事后回填：每条健康度结论在 1h / 4h / 24h 之后到底发生了没有。
 *
 * <p>这是整套体检能被审判的唯一机制。没有它，所有阈值都只能靠感觉调，谁也说不清一条规则是
 * 「提前预警」还是「天天诈唬」。回填只读行情、只写 outcome 三列，绝不改判定本身——允许改判定，
 * 复盘就变成用今天的认知篡改昨天的账。</p>
 *
 * <p>判据尽量用「当时的证据」而不是「现在的看法」：{@code metric} 里已经记了当时的标记价与
 * 强平价/止损价，拿它折成一个距离百分比，再看窗口内价格有没有真的走到那一步。证据不足时写
 * UNKNOWN 而不是猜——宁可承认这一条判不了，也不能让准确率被猜测污染。</p>
 */
@Service
public class VerdictBackfillJob {

    private static final Logger log = LoggerFactory.getLogger(VerdictBackfillJob.class);

    /** 每次最多处理多少条待回填记录（每条要读 24 小时 1m K 线，条数必须封顶）。 */
    static final int DEFAULT_LIMIT = 40;

    /** 回填窗口（小时）。 */
    private static final int[] HORIZONS = { 1, 4, 24 };

    static final String HIT = "HIT";
    static final String MISS = "MISS";
    static final String UNKNOWN = "UNKNOWN";
    static final String NOT_APPLICABLE = "N/A";

    private final HealthVerdictRepository verdictRepository;
    private final KlineRepository klineRepository;
    private final DcaBotRepository dcaBotRepository;
    private final ObjectMapper objectMapper;

    public VerdictBackfillJob(HealthVerdictRepository verdictRepository, KlineRepository klineRepository,
            DcaBotRepository dcaBotRepository, ObjectMapper objectMapper) {
        this.verdictRepository = verdictRepository;
        this.klineRepository = klineRepository;
        this.dcaBotRepository = dcaBotRepository;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${okx.strategy.health.verdict-interval-ms:600000}", initialDelayString = "120000")
    public void scheduledBackfill() {
        try {
            Result result = backfill(DEFAULT_LIMIT);
            if (result.scanned() > 0) {
                log.info("health verdict backfill {}", result.summary());
            }
        } catch (RuntimeException ex) {
            log.warn("health verdict backfill failed", ex);
        }
    }

    /** 一次回填的统计。 */
    public record Result(int scanned, int filled, int unknown, int skipped, long durationMs) {
        String summary() {
            return "scanned=" + scanned + " filled=" + filled + " unknown=" + unknown + " skipped=" + skipped
                    + " in " + durationMs + "ms";
        }
    }

    /** 回填最多 limit 条已过观察窗的判定。 */
    public Result backfill(int limit) {
        long start = System.currentTimeMillis();
        List<HealthVerdictRow> pending = verdictRepository.pendingOutcome(Math.max(1, limit));
        int filled = 0;
        int unknown = 0;
        int skipped = 0;
        for (HealthVerdictRow row : pending) {
            try {
                if (backfillOne(row)) {
                    filled++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException ex) {
                unknown++;
                log.debug("回填 {} 失败：{}", row.id(), ex.toString());
            }
        }
        return new Result(pending.size(), filled, unknown, skipped, System.currentTimeMillis() - start);
    }

    /** 回填一条；返回 true 表示至少写了一档结果。 */
    boolean backfillOne(HealthVerdictRow row) {
        String instId = resolveInstId(row);
        if (instId == null) {
            // 组合层 / 系统层没有可回填的单一价格路径，直接标 N/A 让它离开待办队列。
            verdictRepository.backfillOutcome(row.id(), "24h", NOT_APPLICABLE);
            return false;
        }
        OffsetDateTime checkedAt = row.checkedAt();
        if (checkedAt == null) {
            return false;
        }
        long fromMs = checkedAt.toInstant().toEpochMilli();
        long toMs = fromMs + 24L * 3600_000L;
        List<KlineRow> bars = klineRepository.query(instId, "1m", KlineType.CANDLE.name(), fromMs, toMs,
                1500, false);
        if (bars.isEmpty()) {
            writeUnknown(row.id());
            return true;
        }
        JsonNode metric = parse(row.metricJson());
        double refPx = firstPositive(metric, "markPx", "avgPx", "anchorPx");
        Level level = level(metric, refPx);
        if (!(refPx > 0d) || level == null) {
            writeUnknown(row.id());
            return true;
        }
        for (int horizon : HORIZONS) {
            long until = fromMs + horizon * 3600_000L;
            verdictRepository.backfillOutcome(row.id(), horizon + "h", judge(bars, until, refPx, level));
        }
        return true;
    }

    private void writeUnknown(long id) {
        for (int horizon : HORIZONS) {
            verdictRepository.backfillOutcome(id, horizon + "h", UNKNOWN);
        }
    }

    /**
     * 被威胁的那一边：direction 为 -1 表示跌破、+1 表示涨破、0 表示方向不明（按幅度判）。
     */
    record Level(double distancePct, int direction) {
    }

    /** 从证据里取出「当时离危险还有多远」。取不到返回 null，绝不用默认值兜。 */
    static Level level(JsonNode metric, double refPx) {
        if (metric == null) {
            return null;
        }
        for (String key : List.of("liqPx", "liqPxAllFilled", "stopPx", "slPx")) {
            double px = metric.path(key).asDouble(0d);
            if (px > 0d && refPx > 0d && Math.abs(px - refPx) / refPx > 1e-6) {
                double pct = Math.abs(px - refPx) / refPx * 100d;
                return new Level(pct, px < refPx ? -1 : 1);
            }
        }
        for (String key : List.of("distToLiqPct", "distToStopPct", "breakMovePct")) {
            double pct = metric.path(key).asDouble(0d);
            if (pct > 0d) {
                return new Level(pct, 0);
            }
        }
        return null;
    }

    /**
     * 判一条结论在窗口内有没有兑现。
     *
     * <p>方向明确时只看那一边（多头下跌 / 空头上涨）——用「双向最大波动」判会把任何一次反向拉升都
     * 算成强平预警命中，准确率立刻虚高到没意义。</p>
     */
    static String judge(List<KlineRow> bars, long untilMs, double refPx, Level level) {
        double worst = 0d;
        boolean any = false;
        for (KlineRow bar : bars) {
            if (bar.tsMs() > untilMs) {
                break;
            }
            any = true;
            double low = bar.low() == null ? 0d : bar.low();
            double high = bar.high() == null ? 0d : bar.high();
            double move;
            if (level.direction() < 0) {
                move = low > 0d ? (refPx - low) / refPx * 100d : 0d;
            } else if (level.direction() > 0) {
                move = high > 0d ? (high - refPx) / refPx * 100d : 0d;
            } else {
                double down = low > 0d ? (refPx - low) / refPx * 100d : 0d;
                double up = high > 0d ? (high - refPx) / refPx * 100d : 0d;
                move = Math.max(down, up);
            }
            worst = Math.max(worst, move);
        }
        if (!any) {
            return UNKNOWN;
        }
        return worst >= level.distancePct() ? HIT : MISS;
    }

    /** 给判定找对象标的：COIN 直接用 objectId，BOT 要顺着 algoId 回查。 */
    private String resolveInstId(HealthVerdictRow row) {
        String kind = row.objectKind();
        String id = row.objectId();
        if (id == null || id.isBlank()) {
            return null;
        }
        if (HealthObjectKind.COIN.equals(kind)) {
            return id;
        }
        if (HealthObjectKind.BOT.equals(kind)) {
            try {
                DcaBotRow bot = dcaBotRepository.find(id);
                return bot == null ? null : bot.instId();
            } catch (RuntimeException ex) {
                return null;
            }
        }
        return null;
    }

    private JsonNode parse(String metricJson) {
        if (metricJson == null || metricJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(metricJson);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static double firstPositive(JsonNode metric, String... keys) {
        if (metric == null) {
            return 0d;
        }
        for (String key : keys) {
            double value = metric.path(key).asDouble(0d);
            if (value > 0d && Double.isFinite(value)) {
                return value;
            }
        }
        return 0d;
    }

    /** 供前端展示的一句话口径。 */
    static String describe(Level level) {
        return String.format(Locale.ROOT, "距离 %.2f%%（%s）", level.distancePct(),
                level.direction() < 0 ? "跌破" : level.direction() > 0 ? "涨破" : "双向");
    }
}