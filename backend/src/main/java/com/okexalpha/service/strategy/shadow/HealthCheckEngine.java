package com.okexalpha.service.strategy.shadow;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.config.TradingModeHolder;
import com.okexalpha.service.strategy.live.TradingGate;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.HealthActionLogRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.ShadowRepository.ShadowStrategyRow;
import com.okexalpha.security.OkxCredentials;
import com.okexalpha.service.strategy.health.HealthRunService;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.strategy.health.ActionCooldown;
import com.okexalpha.strategy.health.HealthAction;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.ObjectMapper;

/**
 * 健康度检查（阶段 C / P3）：默认每 60s 一轮，每轮每规则写一行 okx_health_check。
 *
 * <p>覆盖用户 R4 明确要求的三件事：</p>
 * <ul>
 *   <li><b>影子订单运行状态是否需要退出</b>：持仓超时（TIMEOUT_RISK）、距止损/强平过近（NEAR_EXIT）；</li>
 *   <li><b>资金利用率</b>：保证金/权益低于 min-utilization-pct 或高于 max-utilization-pct（UTILIZATION）；</li>
 *   <li><b>后期真实订单</b>：mode 不是 SHADOW 时校验开关与密钥是否就绪（REAL_TRADING_GATE）。</li>
 * </ul>
 *
 * <p>另含数据新鲜度、影子引擎心跳、API 失败率、回补作业占用与「有策略但没开影子仓」等工程性规则。
 * 当 {@code okx.strategy.health.auto-exit=true} 且出现 FAIL 级的 NEAR_EXIT 时，会自动平掉影子持仓
 * （只动本地账本，不发真实订单）。</p>
 */
@Service
public class HealthCheckEngine {

    private static final Logger log = LoggerFactory.getLogger(HealthCheckEngine.class);

    public static final String LEVEL_OK = "OK";
    public static final String LEVEL_WARN = "WARN";
    public static final String LEVEL_FAIL = "FAIL";

    /**
     * 体检明细保留天数的兜底默认值（配置缺失时用）；2026-12-03 口径与其余派生数据一致取一年。
     *
     * <p>容量提醒：这张表是 25 条规则 × 全部对象的逐轮快照，实测日增约 89 万行 / 316 MB
     * （2026-12-02 取证：7 天 6.03M 行 / 2215 MB）。一年 ≈ 3.25 亿行 / 115 GB，比本轮瘦身释放的空间
     * 还多；90 天 ≈ 29 GB。磁盘吃紧时改配置 {@code okx.strategy.health.retention-days} 即可，
     * 下一轮清理立刻按新值生效，不要改这个常量。</p>
     */
    private static final int DEFAULT_HEALTH_RETENTION_DAYS = 365;
    /** 清理节流：每 6 小时最多一次，不必每轮体检都去扫一遍时间条件。 */
    private static final long PURGE_INTERVAL_MS = 6L * 3600_000L;

    /**
     * 体检明细保留天数（可由 okx.strategy.health.retention-days 覆盖）。
     *
     * <p>用字段注入而不是加进 OkxProperties.Strategy.Health record：那个 record 的参数列表被
     * OkxPropertiesBindingTest 与三处构造器钉死，加参数会连带改 defaults() 与绑定断言；
     * 字段注入不动任何签名，单测里不启动 Spring 时字段保持下面的默认值。</p>
     */
    @org.springframework.beans.factory.annotation.Value("${okx.strategy.health.retention-days:365}")
    private int retentionDays = DEFAULT_HEALTH_RETENTION_DAYS;

    private final ShadowRepository repository;
    private final ShadowEngine shadowEngine;
    private final OkxProperties properties;
    private final OkxCredentials credentials;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean running = new AtomicBoolean();
    /** V3 的按币 / 按机器人 / 组合 / 系统全量体检；为 null 表示未接入（单测与最小部署）。 */
    private final HealthRunService healthRunService;
    /** 处置动作流水；为 null 表示未接入（单测），此时不冷却、也不记流水。 */
    private final HealthActionLogRepository actionLog;

    private volatile long lastCheckAtMs;
    /** 上次清理体检明细的时刻（0 表示本进程还没清过）。 */
    private final AtomicLong lastPurgeAtMs = new AtomicLong(0L);
    private volatile String lastSummary = "尚未运行";
    private int ok;
    private int warn;
    private int fail;

    public HealthCheckEngine(ShadowRepository repository, ShadowEngine shadowEngine, OkxProperties properties,
            OkxCredentials credentials, ObjectMapper objectMapper) {
        this(repository, shadowEngine, properties, credentials, objectMapper, null, null);
    }

    /**
     * 兼容构造：只接 V3 体检编排，不接动作流水（无冷却）。
     *
     * <p>保留这条重载是硬约束——{@code HealthCheckEngineAutoExitTest} 用 5 参构造并把 7 参
     * {@code insertHealth} 的调用签名钉死，改签名会直接破坏自动平仓的回归保护。</p>
     */
    public HealthCheckEngine(ShadowRepository repository, ShadowEngine shadowEngine, OkxProperties properties,
            OkxCredentials credentials, ObjectMapper objectMapper, HealthRunService healthRunService) {
        this(repository, shadowEngine, properties, credentials, objectMapper, healthRunService, null);
    }

    /** 完整构造：V3 体检编排 + 处置动作流水（动作后冷却 G4 的依据）。 */
    @org.springframework.beans.factory.annotation.Autowired
    public HealthCheckEngine(ShadowRepository repository, ShadowEngine shadowEngine, OkxProperties properties,
            OkxCredentials credentials, ObjectMapper objectMapper,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            HealthRunService healthRunService,
            @org.springframework.beans.factory.annotation.Autowired(required = false)
            HealthActionLogRepository actionLog) {
        this.repository = repository;
        this.shadowEngine = shadowEngine;
        this.properties = properties;
        this.credentials = credentials;
        this.objectMapper = objectMapper;
        this.healthRunService = healthRunService;
        this.actionLog = actionLog;
    }

    @Scheduled(fixedDelayString = "${okx.strategy.health.interval-ms:60000}",
            initialDelayString = "${okx.strategy.health.initial-delay-ms:60000}")
    public void scheduledCheck() {
        check();
    }

    public long lastCheckAtMs() {
        return lastCheckAtMs;
    }

    public String lastSummary() {
        return lastSummary;
    }

    /** 一轮检查的结果汇总。 */
    public record CheckResult(int ok, int warn, int fail, int autoExited, long durationMs, String summary) {
    }

    public CheckResult check() {
        long start = System.currentTimeMillis();
        if (!properties.strategy().enabled()) {
            lastSummary = "okx.strategy.enabled=false，跳过健康度检查";
            return new CheckResult(0, 0, 0, 0, 0L, lastSummary);
        }
        if (!running.compareAndSet(false, true)) {
            lastSummary = "上一轮健康度检查尚未结束，跳过";
            return new CheckResult(0, 0, 0, 0, 0L, lastSummary);
        }
        OffsetDateTime batch = OffsetDateTime.now();
        ok = 0;
        warn = 0;
        fail = 0;
        int autoExited = 0;
        try {
            purgeHealthChecksQuietly();
            List<ShadowStrategyRow> strategies = shadowEngine.activeStrategies();
            Map<Long, StrategyParams> paramsById = shadowEngine.strategyParams();
            List<ShadowPositionRow> positions = repository.openPositions();
            PortfolioSnapshotRow portfolio = repository.latestPortfolio();

            // 1) 影子引擎心跳
            long tickInterval = Math.max(1000L, properties.strategy().shadow().tickIntervalMs());
            long lastTick = shadowEngine.lastTickAtMs();
            long ageMs = lastTick == 0L ? Long.MAX_VALUE : System.currentTimeMillis() - lastTick;
            String level = lastTick == 0L ? LEVEL_WARN : ageMs > tickInterval * 6 ? LEVEL_FAIL : LEVEL_OK;
            String message = lastTick == 0L ? "影子引擎从未运行（策略数=" + strategies.size() + "）"
                    : "影子引擎最近一轮 " + seconds(ageMs) + " 秒前（间隔 " + tickInterval + "ms）";
            count(record(batch, "SHADOW_SCHEDULER", level, "GLOBAL", null, message,
                    map("ageMs", ageMs, "tickIntervalMs", tickInterval, "strategies", strategies.size())));

            // 2) 行情新鲜度（1m K 线）
            // latestKlineTs 只查最近 7 天（hypertable 只扫最近 chunk），所以 null 的含义是
            // 「近 7 天没有 1m K 线」，不是「库内从未有过」。
            Long latestKline = repository.latestKlineTs("1m");
            long staleMs = latestKline == null ? Long.MAX_VALUE : System.currentTimeMillis() - latestKline;
            String marketLevel = staleMs > 2L * 3_600_000L ? LEVEL_WARN : LEVEL_OK;
            count(record(batch, "MARKET_DATA_FRESH", marketLevel, "GLOBAL", null,
                    latestKline == null ? "近 7 天没有 1m K 线（检查增量同步/回补）"
                            : "最新 1m K 线 " + seconds(staleMs) + " 秒前",
                    map("staleMs", staleMs, "latestKlineTs", latestKline)));

            // 3) 资金利用率
            if (portfolio == null || portfolio.equityUsd() == null || portfolio.equityUsd() <= 0d) {
                count(record(batch, "UTILIZATION", LEVEL_WARN, "PORTFOLIO", null, "还没有组合快照或权益为 0",
                        map("equityUsd", 0)));
            } else {
                double equity = portfolio.equityUsd();
                double gross = portfolio.grossNotionalUsd() == null ? 0d : portfolio.grossNotionalUsd();
                double margin = 0d;
                for (ShadowPositionRow pos : positions) {
                    margin += pos.marginUsd() == null ? 0d : pos.marginUsd();
                }
                double utilPct = equity <= 0d ? 0d : margin / equity * 100d;
                int min = properties.strategy().health().minUtilizationPct();
                int max = properties.strategy().health().maxUtilizationPct();
                String utilLevel = utilPct < min || utilPct > max ? LEVEL_WARN : LEVEL_OK;
                count(record(batch, "UTILIZATION", utilLevel, "PORTFOLIO", null,
                        String.format(java.util.Locale.ROOT, "资金利用率 %.1f%%（区间 %d%%~%d%%）", utilPct, min, max),
                        map("utilizationPct", utilPct, "marginUsd", margin, "grossNotionalUsd", gross,
                                "equityUsd", equity, "minPct", min, "maxPct", max)));
            }

            // 4) 逐仓退出风险（超时 / 距止损 / 距强平）
            // 只有真正命中 FAIL 的持仓才进这个列表：自动平仓必须逐笔精确制导
            List<ShadowPositionRow> nearExitPositions = new ArrayList<>(2);
            for (ShadowPositionRow pos : positions) {
                StrategyParams params = paramsById.get(pos.strategyId() == null ? -1L : pos.strategyId());
                double mark = pos.markPx() == null ? (pos.entryPx() == null ? 0d : pos.entryPx()) : pos.markPx();
                boolean longSide = StrategyParams.LONG.equals(pos.side());
                if (mark <= 0d) {
                    continue;
                }
                double liq = pos.liqPx() == null ? 0d : pos.liqPx();
                double liqDistancePct = liq <= 0d ? 100d : Math.abs(mark - liq) / mark * 100d;
                long heldHours = pos.openedAt() == null ? 0L
                        : Duration.between(pos.openedAt(), OffsetDateTime.now()).toHours();
                int maxHoldHours = params == null ? 48 : params.maxHoldHours();
                List<String> reasons = new ArrayList<>(3);
                String posLevel = LEVEL_OK;
                if (liqDistancePct < 15d) {
                    reasons.add(String.format(java.util.Locale.ROOT, "距强平 %.1f%%", liqDistancePct));
                    posLevel = LEVEL_FAIL;
                    nearExitPositions.add(pos);
                }
                if (heldHours >= maxHoldHours) {
                    reasons.add("持仓 " + heldHours + "h ≥ 上限 " + maxHoldHours + "h");
                    if (LEVEL_OK.equals(posLevel)) {
                        posLevel = LEVEL_WARN;
                    }
                }
                // pos.sz() 是「合约张数」，ShadowMath.stopPrice 要的是「币数量」：
                // 直接传 sz 会把止损距离放大/缩小 ctVal 倍（BTC 100 倍、DOGE 1/1000），
                // 于是这条规则长期误报 WARN，真正贴近止损的仓位反而被淹没。以名义金额反算币数量。
                double coinQty = pos.notionalUsd() != null && pos.notionalUsd() > 0d && pos.entryPx() != null
                        && pos.entryPx() > 0d ? pos.notionalUsd() / pos.entryPx() : pos.sz();
                if (params != null && pos.entryPx() != null && pos.marginUsd() != null && coinQty > 0d) {
                    double stop = com.okexalpha.strategy.engine.ShadowMath.stopPrice(pos.entryPx(), longSide,
                            params.stopLossPct(), pos.marginUsd(), coinQty);
                    double stopDistancePct = Math.abs(mark - stop) / mark * 100d;
                    if (stopDistancePct < 2d) {
                        reasons.add(String.format(java.util.Locale.ROOT, "距止损 %.1f%%", stopDistancePct));
                        if (!LEVEL_FAIL.equals(posLevel)) {
                            posLevel = LEVEL_WARN;
                        }
                    }
                }
                String posMessage = reasons.isEmpty() ? "正常（无退出信号）" : String.join("；", reasons);
                count(record(batch, "POSITION_EXIT", posLevel, "STRATEGY:" + pos.strategyId(), pos.instId(),
                        posMessage, map("heldHours", heldHours, "maxHoldHours", maxHoldHours,
                                "liqDistancePct", liqDistancePct, "markPx", mark, "side", pos.side())));
            }

            // 5) 资金费逆风（持仓方向与资金费收取方向相反且费率偏大）
            for (ShadowPositionRow pos : positions) {
                Double rate = repository.latestFundingRate(pos.instId());
                if (rate == null) {
                    continue;
                }
                boolean longSide = StrategyParams.LONG.equals(pos.side());
                double headwind = longSide ? rate : -rate;
                String fundLevel = headwind > 0.0005d ? LEVEL_WARN : LEVEL_OK;
                count(record(batch, "FUNDING_HEADWIND", fundLevel, "STRATEGY:" + pos.strategyId(), pos.instId(),
                        String.format(java.util.Locale.ROOT, "资金费率 %.4f%%，持仓方向%s", rate * 100d,
                                headwind > 0d ? "不利（付资金费）" : "有利（收资金费）"),
                        map("fundingRate", rate, "headwind", headwind)));
            }

            // 6) 有策略但没有影子持仓
            String noPosLevel = strategies.isEmpty() ? LEVEL_OK
                    : positions.isEmpty() ? LEVEL_WARN : LEVEL_OK;
            count(record(batch, "NO_SHADOW_POSITIONS", noPosLevel, "GLOBAL", null,
                    strategies.isEmpty() ? "没有 CANDIDATE/PROMOTED 影子策略（先在回测页提升一个）"
                            : positions.isEmpty() ? "有 " + strategies.size() + " 个影子策略但 0 个持仓（检查 universe/最小下单量/行情）"
                                    : "影子持仓 " + positions.size() + " 个",
                    map("strategies", strategies.size(), "positions", positions.size())));

            // 7) 真实下单门禁
            OkxProperties.Strategy.Trading trading = properties.strategy().trading();
            String effectiveMode = TradingModeHolder.effectiveOr(TradingGate.normalizeMode(trading.mode()));
            boolean realMode = !"SHADOW".equalsIgnoreCase(effectiveMode);
            boolean credentialsReady = credentials.current().ready();
            String gateLevel = realMode && !trading.enabled() ? LEVEL_WARN
                    : realMode && !credentialsReady ? LEVEL_FAIL : LEVEL_OK;
            count(record(batch, "REAL_TRADING_GATE", gateLevel, "GLOBAL", null,
                    realMode ? "mode=" + effectiveMode + "，enabled=" + trading.enabled() + "，密钥来源="
                            + credentials.current().source() + "，" + (credentialsReady ? "齐全" : "缺失")
                            : "mode=SHADOW，仅本地记账（不发真实订单）",
                    map("mode", effectiveMode, "enabled", trading.enabled())));

            // 8) API 失败率（近 10 分钟）
            long[] api = repository.apiOutcomeCounts(10);
            double failPct = api[0] == 0 ? 0d : api[1] * 100d / api[0];
            String apiLevel = failPct > 20d ? LEVEL_WARN : LEVEL_OK;
            count(record(batch, "API_ERROR_RATE", apiLevel, "GLOBAL", null,
                    String.format(java.util.Locale.ROOT, "近 10 分钟 %d 次调用，失败 %d 次（%.1f%%）", api[0], api[1], failPct),
                    map("total", api[0], "failed", api[1], "failPct", failPct)));

            // 9) 回补作业占用（大批补拉期间影子行情可能被限流拖慢）
            long runningBackfills = repository.countRunningBackfills();
            count(record(batch, "BACKFILL_LOAD", runningBackfills > 0 ? LEVEL_WARN : LEVEL_OK, "GLOBAL", null,
                    runningBackfills > 0 ? runningBackfills + " 个补拉作业在跑，行情/下单可能被限流"
                            : "没有运行中的补拉作业",
                    map("runningJobs", runningBackfills)));

            // FAIL 级退出风险 → 按 auto-exit-mode 决定动不动手（只平命中的那几笔，只动影子账本）
            String autoExitMode = properties.strategy().health().effectiveAutoExitMode();
            if (!nearExitPositions.isEmpty() && !"OFF".equals(autoExitMode)) {
                List<ShadowPositionRow> targets = "REDUCE".equals(autoExitMode)
                        ? imminentOnly(nearExitPositions)
                        : nearExitPositions;
                autoExited = autoExit(targets, paramsById, batch, System.currentTimeMillis());
            }

            // 10) V3 全量体检：按币 / 按机器人 / 组合 / 系统（规则与仲裁在 HealthRunService 里）
            runV3Health(batch);

            long duration = System.currentTimeMillis() - start;
            lastSummary = "ok=" + ok + " warn=" + warn + " fail=" + fail + " autoExited=" + autoExited;
            log.info("health check {} in {}ms", lastSummary, duration);
            return new CheckResult(ok, warn, fail, autoExited, duration, lastSummary);
        } catch (RuntimeException ex) {
            lastSummary = "健康度检查异常：" + ex;
            log.warn("health check failed", ex);
            return new CheckResult(ok, warn, fail, autoExited, System.currentTimeMillis() - start, lastSummary);
        } finally {
            lastCheckAtMs = System.currentTimeMillis();
            running.set(false);
        }

    }

    /**
     * REDUCE 模式只处理「已经很近」的那几笔。
     *
     * <p>旧的 15% 一刀切对 BTC 是永不触发、对小币是天天触发；这里退化成一条更窄的绝对线，
     * 真正的按币判断交给 V3 的概率规则。REDUCE 的语义是「先砍最危险的」，不是「全都砍」。</p>
     */
    private static List<ShadowPositionRow> imminentOnly(List<ShadowPositionRow> positions) {
        List<ShadowPositionRow> out = new java.util.ArrayList<>();
        for (ShadowPositionRow pos : positions) {
            double mark = pos.markPx() == null ? 0d : pos.markPx();
            double liq = pos.liqPx() == null ? 0d : pos.liqPx();
            if (mark > 0d && liq > 0d && Math.abs(mark - liq) / mark < 0.05d) {
                out.add(pos);
            }
        }
        return out;
    }

    /** 跑一轮 V3 体检；失败只记日志，绝不让它影响旧的 9 条规则与自动平仓的结果。 */
    private void runV3Health(OffsetDateTime batch) {
        if (healthRunService == null) {
            return;
        }
        try {
            // 必须复用本轮 batch：门禁用 checked_at = max(checked_at) 对齐，各写各的批次会让 V3 结论被漏读。
            HealthRunService.RunResult result = healthRunService.run(batch);
            if (result != null) {
                log.info("health v3 {}", result.summary());
            }
        } catch (RuntimeException ex) {
            log.warn("health v3 本轮失败，旧规则结果不受影响", ex);
        }
    }

    /** 兼容旧调用点的无操作形参（计数在 record 内完成）。 */
    private void count(Object ignored) {
    }

    /** 生效的体检保留天数：非正值退回默认值，避免误配成 0 把明细全删光。 */
    private int healthRetentionDays() {
        return retentionDays > 0 ? retentionDays : DEFAULT_HEALTH_RETENTION_DAYS;
    }

    /**
     * 按天清理体检明细（保留 {@link #healthRetentionDays()} 天，默认一年）。
     *
     * <p>不做的话这张表按 60 秒一轮、每轮数百行无限增长，最终连门禁每轮都要跑的
     * {@code max(checked_at)} 都变慢——一个监控表拖慢它自己监控的链路。</p>
     */
    private void purgeHealthChecksQuietly() {
        long now = System.currentTimeMillis();
        long last = lastPurgeAtMs.get();
        if (last != 0L && now - last < PURGE_INTERVAL_MS) {
            return;
        }
        if (!lastPurgeAtMs.compareAndSet(last, now)) {
            return;
        }
        try {
            long removed = repository.purgeHealthChecks(healthRetentionDays());
            if (removed > 0L) {
                log.info("health checks purged: {} rows older than {} days", removed, healthRetentionDays());
            }
        } catch (RuntimeException ex) {
            log.warn("清理体检明细失败（不影响本轮判定）：{}", ex.toString());
        }
    }

    private Object record(OffsetDateTime batch, String rule, String level, String scope, String instId,
            String message, Map<String, Object> metric) {
        if (LEVEL_OK.equals(level)) {
            ok++;
        } else if (LEVEL_WARN.equals(level)) {
            warn++;
        } else if (LEVEL_FAIL.equals(level)) {
            fail++;
        }
        String metricJson;
        try {
            metricJson = objectMapper.writeValueAsString(metric);
        } catch (RuntimeException ex) {
            metricJson = null;
        }
        repository.insertHealth(batch, rule, level, scope, instId, message, metricJson);
        return null;
    }

    /**
     * 自动平仓：只处理本轮被判定为 FAIL 的持仓，逐笔走影子引擎的强制平仓通道。
     *
     * <p>旧实现遍历 {@code repository.openPositions()} 全平，且用上一 tick 的 {@code unrealizedPnl} 入账，
     * 一次误报就把所有正常持仓清零并留下过期盈亏。现在改为：只平目标持仓、按当前标记价重算（含手续费/资金费）。</p>
     */
    private int autoExit(List<ShadowPositionRow> targets, Map<Long, StrategyParams> paramsById, OffsetDateTime batch,
            long nowMs) {
        int closed = 0;
        long cooldownMs = properties.strategy().health().actionCooldownMs();
        for (ShadowPositionRow pos : targets) {
            double mark = pos.markPx() == null ? (pos.entryPx() == null ? 0d : pos.entryPx()) : pos.markPx();
            if (mark <= 0d) {
                continue;
            }
            long lastActionAtMs = lastActionAtMs(pos.instId());
            if (ActionCooldown.active(lastActionAtMs, nowMs, cooldownMs)) {
                // 冷却期内不重复动手。注意这里记 OK 而不是 WARN：风险本身每轮仍由 V3 的 POS_ 规则独立上报，
                // 被压住的只是「动作」这一层；记 WARN 会让一个持续走弱的仓位每轮都刷一条告警，稀释真正的告警。
                count(record(batch, "AUTO_EXIT_SKIPPED", LEVEL_OK, "STRATEGY:" + pos.strategyId(), pos.instId(),
                        String.format(java.util.Locale.ROOT,
                                "冷却中不重复平仓：上次动作 %.1f 分钟前，冷却 %.1f 分钟，解除于 %s",
                                (nowMs - lastActionAtMs) / 60_000d, cooldownMs / 60_000d,
                                java.time.Instant.ofEpochMilli(ActionCooldown.untilMs(lastActionAtMs, cooldownMs))),
                        map("positionId", pos.id(), "lastActionAtMs", lastActionAtMs, "cooldownMs", cooldownMs)));
                continue;
            }
            StrategyParams params = pos.strategyId() == null ? shadowEngine.defaultParams()
                    : paramsById.getOrDefault(pos.strategyId(), shadowEngine.defaultParams());
            if (!shadowEngine.forceClose(pos, params, "AUTO_EXIT", mark)) {
                continue;
            }
            count(record(batch, "AUTO_EXIT", LEVEL_WARN, "STRATEGY:" + pos.strategyId(), pos.instId(),
                    String.format(java.util.Locale.ROOT, "自动平仓（距强平过近）mark=%.6f", mark),
                    map("positionId", pos.id(), "markPx", mark, "sz", pos.sz())));
            logAction(pos, mark);
            closed++;
        }
        return closed;
    }

    /**
     * 该币上次被自动平仓的时刻；查不到（无流水表 / 从未动作 / 查询失败）一律按 0 处理。
     *
     * <p>查询失败时返回 0 会让冷却失效、退回旧行为（每轮都可能再平），这是刻意的：
     * 宁可重复平仓也不要因为一次数据库抖动把该平的仓位放着不动。</p>
     */
    private long lastActionAtMs(String instId) {
        if (actionLog == null || instId == null) {
            return 0L;
        }
        try {
            return actionLog.lastActedAt(HealthObjectKind.COIN, instId, "POS_LIQ_PROXIMITY")
                    .map(at -> at.toInstant().toEpochMilli())
                    .orElse(0L);
        } catch (RuntimeException ex) {
            log.warn("查动作流水失败，本轮不冷却 instId={}：{}", instId, ex.toString());
            return 0L;
        }
    }

    /** 把这次真实处置落到动作流水；写失败只记日志，不影响已经完成的平仓。 */
    private void logAction(ShadowPositionRow pos, double mark) {
        if (actionLog == null || pos.instId() == null) {
            return;
        }
        try {
            actionLog.insert(HealthObjectKind.COIN, pos.instId(), "POS_LIQ_PROXIMITY",
                    HealthAction.CLOSE_ALL,
                    String.format(java.util.Locale.ROOT, "距强平过近自动平仓 mark=%.6f", mark),
                    map("positionId", pos.id(), "markPx", mark, "liqPx", pos.liqPx(), "sz", pos.sz(),
                            "strategyId", pos.strategyId()),
                    "SYSTEM");
        } catch (RuntimeException ex) {
            log.warn("写动作流水失败 instId={}：{}", pos.instId(), ex.toString());
        }
    }

    private static long seconds(long millis) {
        return millis == Long.MAX_VALUE ? -1L : millis / 1000L;
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return out;
    }
}
