package com.okexalpha.service.strategy.autopilot;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.config.TradingModeHolder;
import com.okexalpha.domain.AutopilotRunRow;
import com.okexalpha.domain.Bar;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.ConflictException;
import com.okexalpha.repository.AutopilotRepository;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.BacktestService;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.LiveTradingService;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.strategy.engine.ParamRanges;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.web.dto.BacktestRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.okexalpha.web.dto.LiveOrderRequest;

import jakarta.annotation.PostConstruct;

/**
 * 自动寻优（autopilot）：每 N 天到期自动「全量回测 → 挑 CANDIDATE → 提升策略 → 开影子 → （可选）开真实单」。
 *
 * <p>链路与页面的手动流程一一对应，唯一区别是判定来源：只认回测判定的 {@code verdict='CANDIDATE'}
 * 聚合行，没有候选就不提升（防过拟合闸门已在回测里执行，这里不再放宽）。</p>
 *
 * <p>真实单是一串闸门叠加的：</p>
 * <ol>
 *   <li>页面配置 {@code auto_real=true}，且只允许在 {@code auto_promote} 打开时保存；</li>
 *   <li>yml {@code okx.strategy.trading.enabled=true}；</li>
 *   <li>门禁 {@link GateReport} 的 mode=REAL 且 liveAllowed=true；</li>
 *   <li>当日真实名义 &lt; {@code max-daily-notional-usd}；</li>
 *   <li>该币没有已持有的真实仓位；</li>
 *   <li>最小下单量快照可用（tradable、minSz&gt;0、每张名义&gt;0）。</li>
 * </ol>
 * <p>任一条不满足就整批跳过真实单（fail-closed），并把原因写进执行记录 detail。</p>
 *
 * <p>v1 边界：自动实盘只开<b>首层</b>仓（最小可开张数），不平仓、不加仓——仓位管理与风控仍由
 * 影子引擎和健康检查负责，避免自动链路在无人值守时做出不可逆动作。</p>
 */
@Service
public class AutopilotService {

    private static final Logger log = LoggerFactory.getLogger(AutopilotService.class);

    /** 排期与日额度都按交易所账本时区（与 daily-batch 的 08:30 口径一致）。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    /** 与 BacktestService.MAX_COINS 对齐（护栏，覆盖全市场 543 个 live SWAP）。 */
    public static final int MAX_COINS = 600;
    public static final int MIN_INTERVAL_DAYS = 1;
    public static final int MAX_INTERVAL_DAYS = 30;
    /**
     * 单批真实下单笔数的护栏：真正限制金额的是日名义额上限与「已有持仓不叠加」，
     * 笔数上限只防手滑填出天文数字。
     */
    public static final int MAX_REAL_ORDERS = 500;
    /** SKIPPED 后的重试冷却：避免回测长时间占位时每分钟插一条跳过记录。 */
    static final long SKIP_RETRY_COOLDOWN_MS = 10 * 60_000L;

    private final AutopilotRepository repository;
    private final BacktestRepository backtestRepository;
    private final BacktestService backtestService;
    private final ShadowEngine shadowEngine;
    private final ShadowRepository shadowRepository;
    private final LiveTradingService liveTradingService;
    private final OkxTradeClient tradeClient;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final Executor executor;

    /** 进程内幂等位：scheduledTick 与手动运行互斥（DB 侧还有 hasRunningRun 兜底）。 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${okx.strategy.autopilot.max-runtime-minutes:180}")
    private int maxRuntimeMinutes = 180;

    @Value("${okx.strategy.autopilot.poll-interval-ms:5000}")
    private long pollIntervalMs = 5000L;

    public AutopilotService(AutopilotRepository repository, BacktestRepository backtestRepository,
            BacktestService backtestService, ShadowEngine shadowEngine, ShadowRepository shadowRepository,
            LiveTradingService liveTradingService, OkxTradeClient tradeClient, OkxProperties properties,
            ObjectMapper objectMapper, @Qualifier("autopilotExecutor") Executor executor) {
        this.repository = repository;
        this.backtestRepository = backtestRepository;
        this.backtestService = backtestService;
        this.shadowEngine = shadowEngine;
        this.shadowRepository = shadowRepository;
        this.liveTradingService = liveTradingService;
        this.tradeClient = tradeClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.executor = executor;
    }

    /** 启动恢复：上次进程遗留的 RUNNING 没有可续进度，标 FAILED 释放幂等位。 */
    @PostConstruct
    public void recover() {
        try {
            int n = repository.markInterrupted("进程重启，自动寻优记录被中断");
            if (n > 0) {
                log.warn("自动寻优：{} 条遗留 RUNNING 记录标为 FAILED", n);
            }
        } catch (RuntimeException ex) {
            log.warn("自动寻优启动恢复失败：{}", ex.toString());
        }
    }

    // ------------------------------------------------------------ 排期

    /**
     * 下次到期时刻（毫秒）。
     *
     * <ul>
     *   <li>没有已结束记录：取"严格晚于 now 的下一个 runAt"（今天已过则明天）；</li>
     *   <li>有记录：上一条的本地日期 + intervalDays 天的 runAt（已过 = 立即到期）。</li>
     * </ul>
     */
    public static long nextDueAt(Long lastTerminalStartedMs, int intervalDays, String runAt, ZoneId zone,
            long nowMs) {
        if (zone == null) {
            throw new IllegalArgumentException("zone is required");
        }
        LocalTime time = LocalTime.parse(runAt, HH_MM);
        if (lastTerminalStartedMs == null) {
            ZonedDateTime now = Instant.ofEpochMilli(nowMs).atZone(zone);
            ZonedDateTime candidate = now.toLocalDate().atTime(time).atZone(zone);
            if (!candidate.isAfter(now)) {
                candidate = candidate.plusDays(1);
            }
            return candidate.toInstant().toEpochMilli();
        }
        ZonedDateTime last = Instant.ofEpochMilli(lastTerminalStartedMs).atZone(zone);
        LocalDate base = last.toLocalDate().plusDays(Math.max(MIN_INTERVAL_DAYS, intervalDays));
        return base.atTime(time).atZone(zone).toInstant().toEpochMilli();
    }

    /**
     * 上一次因「已有回测在跑」被 SKIPPED 时，10 分钟内不再重试：
     * 否则每分钟插一条 SKIPPED，回测跑几小时就把运行记录刷爆。排期本身不会被推进，回测一结束就继续。
     */
    static boolean withinSkipCooldown(String lastStatus, Long lastStartedMs, long nowMs) {
        if (!"SKIPPED".equals(lastStatus) || lastStartedMs == null) {
            return false;
        }
        return nowMs - lastStartedMs < SKIP_RETRY_COOLDOWN_MS;
    }

    @Scheduled(fixedDelayString = "${okx.strategy.autopilot.tick-interval-ms:60000}",
            initialDelayString = "60000")
    public void scheduledTick() {
        if (!properties.strategy().enabled()) {
            return;
        }
        try {
            if (!running.get() && repository.hasRunningRun()) {
                repository.markInterrupted("自动寻优记录残留 RUNNING（进程重启），标失败");
            }
            AutopilotRepository.Config config = repository.findConfig();
            if (!config.enabled()) {
                return;
            }
            long now = System.currentTimeMillis();
            AutopilotRunRow lastAny = repository.lastRun();
            if (withinSkipCooldown(lastAny == null ? null : lastAny.status(),
                    lastAny == null || lastAny.startedAt() == null ? null : lastAny.startedAt().toInstant().toEpochMilli(),
                    now)) {
                return;
            }
            AutopilotRunRow last = repository.lastTerminalRun();
            long due = nextDueAt(last == null || last.startedAt() == null ? null
                    : last.startedAt().toInstant().toEpochMilli(), config.intervalDays(), config.runAt(), ZONE, now);
            if (now < due) {
                return;
            }
            log.info("自动寻优到期（due={}），开始执行", Instant.ofEpochMilli(due).atZone(ZONE));
            startRun("SCHEDULE", config);
        } catch (ConflictException ex) {
            log.info("自动寻优跳过：{}", ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("自动寻优调度失败：{}", ex.toString());
        }
    }

    // ------------------------------------------------------------ 接口

    public Map<String, Object> status() {
        AutopilotRepository.Config config = repository.findConfig();
        AutopilotRunRow last = repository.lastRun();
        AutopilotRunRow lastTerminal = repository.lastTerminalRun();
        long now = System.currentTimeMillis();
        long dueAt = nextDueAt(lastTerminal == null || lastTerminal.startedAt() == null ? null
                : lastTerminal.startedAt().toInstant().toEpochMilli(), config.intervalDays(), config.runAt(), ZONE,
                now);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("config", configMap(config));
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("dueAt", Instant.ofEpochMilli(dueAt).atZone(ZONE).toString());
        schedule.put("dueAtMs", dueAt);
        schedule.put("isDue", config.enabled() && now >= dueAt);
        schedule.put("zone", ZONE.getId());
        out.put("schedule", schedule);
        out.put("lastRun", last == null ? null : runMap(last));
        out.put("running", running.get() || repository.hasRunningRun());
        out.put("backtestRunning", backtestRepository.countActive() > 0);
        out.put("trading", tradingMap());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("coinLimitMax", MAX_COINS);
        limits.put("combosMax", ParamRanges.DEFAULT_EXPAND_LIMIT);
        limits.put("intervalDaysMin", MIN_INTERVAL_DAYS);
        limits.put("intervalDaysMax", MAX_INTERVAL_DAYS);
        limits.put("maxRealOrdersMax", MAX_REAL_ORDERS);
        limits.put("bars", List.of("1m", "5m", "15m", "1H", "4H", "1D"));
        out.put("limits", limits);
        return out;
    }

    /** 配置更新（部分字段）：先合并 + 校验，再落库。auto_real 只在 REAL 模式下允许打开。 */
    public Map<String, Object> updateConfig(ConfigUpdate update) {
        AutopilotRepository.Config merged = merge(repository.findConfig(), update);
        if (merged.autoReal()) {
            String mode = TradingModeHolder.effectiveOr(properties.strategy().trading().mode());
            if (!TradingModeHolder.REAL.equals(mode)) {
                throw new BadRequestException("打开 auto_real 前必须先把交易模式切到 REAL（当前 " + mode + "）");
            }
            if (!properties.strategy().trading().enabled()) {
                throw new BadRequestException("打开 auto_real 前必须先在配置里打开 okx.strategy.trading.enabled");
            }
        }
        String actor = update.actor() == null || update.actor().isBlank() ? "web" : update.actor().trim();
        repository.saveConfig(new AutopilotRepository.Config(merged.enabled(), merged.intervalDays(),
                merged.runAt(), merged.bar(), merged.coinLimit(), merged.combos(), merged.autoPromote(),
                merged.autoShadow(), merged.autoReal(), merged.maxRealOrders(), actor, null));
        log.info("自动寻优配置更新（{}）：{}", actor, repository.findConfig());
        return status();
    }

    /** 页面「立即运行」：不受 enabled 与到期时间约束，但仍需没有正在跑的自动寻优。 */
    public Map<String, Object> runNow() {
        return startRun("MANUAL", repository.findConfig());
    }

    public Map<String, Object> runs(int limit, int offset) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", repository.countRuns());
        out.put("items", repository.listRuns(limit, offset).stream().map(AutopilotService::runMap).toList());
        return out;
    }

    // ------------------------------------------------------------ 配置合并与校验

    /** 页面提交的部分配置（null = 保持原值）。 */
    public record ConfigUpdate(Boolean enabled, Integer intervalDays, String runAt, String bar, Integer coinLimit,
            Integer combos, Boolean autoPromote, Boolean autoShadow, Boolean autoReal, Integer maxRealOrders,
            String actor) {
    }

    /** 开单类型（页面下拉）：NONE=仅回测、SHADOW=只开影子、REAL=只开真实、BOTH=影子和真实都开。 */
    public static final java.util.List<String> ORDER_TYPES = java.util.List.of("NONE", "SHADOW", "REAL", "BOTH");

    /** 开单类型 → {autoShadow, autoReal}；未知值抛 400。纯函数，页面与接口共用同一口径。 */
    public static boolean[] orderTypeFlags(String orderType) {
        String type = orderType == null ? "" : orderType.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (type) {
            case "NONE" -> new boolean[] {false, false};
            case "", "SHADOW" -> new boolean[] {true, false};
            case "REAL" -> new boolean[] {false, true};
            case "BOTH" -> new boolean[] {true, true};
            default -> throw new BadRequestException("order_type 必须是 NONE/SHADOW/REAL/BOTH，收到：" + orderType);
        };
    }

    /** 两个开关 → 开单类型（状态回显，与 {@link #orderTypeFlags(String)} 互逆）。 */
    public static String orderTypeOf(boolean autoShadow, boolean autoReal) {
        if (autoShadow && autoReal) {
            return "BOTH";
        }
        if (autoReal) {
            return "REAL";
        }
        return autoShadow ? "SHADOW" : "NONE";
    }

    /**
     * 自动寻优用的内置参数范围（取代回测服务默认的 648 组网格）。
     *
     * <p>为什么不直接用 648 组内置网格：它的取值是 lev{3,5,10} × layers{3,5,8} × step{1.5,2.5,4} ×
     * scale{1,1.5} × TP{1,2,3} × SL{15,25}，杠杆和层数都偏高。实测（20 币、1H、90 天、2 线程）：
     * 648 组里 <b>IS 回撤 &lt; 40% 的组数为 0</b>，OOS 回撤 &lt; 25% 也是 0，CANDIDATE 结构上不可能出现，
     * 于是自动寻优永远「没有候选 → 不提升 → 不开单」。同口径换成本范围（2880 组）后 IS 回撤最小
     * 28.84%，产出 20 个 CANDIDATE。</p>
     *
     * <p>范围口径 = 低杠杆（1–3）+ 浅层（2–3 层）+ 宽加仓间距（3–8%）+ 大于止损的止盈（TP 2–6% /
     * SL 8–20%），即「宁可少赚、先把回撤压在闸门内」。展开 5040 组，实际按配置的 combos 抽样。</p>
     */
    public static ParamRanges defaultRanges() {
        return new ParamRanges(
                new ParamRanges.Range(1d, 3d, 1d),
                new ParamRanges.Range(2d, 3d, 1d),
                new ParamRanges.Range(3d, 8d, 1d),
                new ParamRanges.Range(1d, 1.5d, 0.5d),
                new ParamRanges.Range(2d, 6d, 1d),
                new ParamRanges.Range(8d, 20d, 2d),
                null);
    }

    /** 合并 + 校验（纯函数，便于单测）：非法值抛 {@link BadRequestException}。 */
    public static AutopilotRepository.Config merge(AutopilotRepository.Config current, ConfigUpdate update) {
        boolean enabled = update.enabled() == null ? current.enabled() : update.enabled();
        int intervalDays = update.intervalDays() == null ? current.intervalDays() : update.intervalDays();
        if (intervalDays < MIN_INTERVAL_DAYS || intervalDays > MAX_INTERVAL_DAYS) {
            throw new BadRequestException("interval_days 必须在 " + MIN_INTERVAL_DAYS + "~" + MAX_INTERVAL_DAYS
                    + " 之间，收到：" + intervalDays);
        }
        String runAt = update.runAt() == null || update.runAt().isBlank() ? current.runAt() : update.runAt().trim();
        if (runAt.length() != 5) {
            throw new BadRequestException("run_at 必须是 HH:mm（24 小时制），收到：" + runAt);
        }
        LocalTime parsed;
        try {
            parsed = LocalTime.parse(runAt, HH_MM);
        } catch (DateTimeParseException ex) {
            throw new BadRequestException("run_at 必须是 HH:mm（24 小时制），收到：" + runAt);
        }
        // ofPattern 默认 SMART 解析："24:00" 会归一成 00:00、"23:60" 会归一成 23:59；回写比对才算严格 24 小时制
        if (!HH_MM.format(parsed).equals(runAt)) {
            throw new BadRequestException("run_at 必须是 HH:mm（24 小时制），收到：" + runAt);
        }
        String bar = update.bar() == null || update.bar().isBlank() ? current.bar() : update.bar().trim();
        try {
            Bar.fromCode(bar);
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("bar 不是合法的 K 线周期：" + bar);
        }
        int coinLimit = update.coinLimit() == null ? current.coinLimit() : update.coinLimit();
        if (coinLimit < 1 || coinLimit > MAX_COINS) {
            throw new BadRequestException("coin_limit 必须在 1~" + MAX_COINS + " 之间，收到：" + coinLimit);
        }
        int combos = update.combos() == null ? current.combos() : update.combos();
        if (combos < 1 || combos > ParamRanges.DEFAULT_EXPAND_LIMIT) {
            throw new BadRequestException("combos 必须在 1~" + ParamRanges.DEFAULT_EXPAND_LIMIT + " 之间，收到：" + combos);
        }
        boolean autoPromote = update.autoPromote() == null ? current.autoPromote() : update.autoPromote();
        boolean autoShadow = update.autoShadow() == null ? current.autoShadow() : update.autoShadow();
        boolean autoReal = update.autoReal() == null ? current.autoReal() : update.autoReal();
        int maxRealOrders = update.maxRealOrders() == null ? current.maxRealOrders() : update.maxRealOrders();
        if (maxRealOrders < 1 || maxRealOrders > MAX_REAL_ORDERS) {
            throw new BadRequestException("max_real_orders 必须在 1~" + MAX_REAL_ORDERS + " 之间，收到：" + maxRealOrders);
        }
        if (autoReal && !autoPromote) {
            throw new BadRequestException("auto_real 依赖 auto_promote：先打开自动提升，才能自动下真实单");
        }
        return new AutopilotRepository.Config(enabled, intervalDays, runAt, bar, coinLimit, combos, autoPromote,
                autoShadow, autoReal, maxRealOrders, current.updatedBy(), current.updatedAt());
    }

    // ------------------------------------------------------------ 执行

    private Map<String, Object> startRun(String trigger, AutopilotRepository.Config config) {
        if (!running.compareAndSet(false, true)) {
            throw new ConflictException("自动寻优正在运行，请等本次结束");
        }
        long runId;
        try {
            if (repository.hasRunningRun()) {
                throw new ConflictException("自动寻优正在运行（数据库记录 RUNNING）");
            }
            runId = repository.insertRun(trigger);
        } catch (RuntimeException ex) {
            running.set(false);
            throw ex;
        }
        try {
            executor.execute(() -> runGuarded(runId, trigger, config));
        } catch (RuntimeException ex) {
            running.set(false);
            repository.finishRun(runId, "FAILED", 0, 0, null, null, "提交执行失败：" + ex.getMessage());
            throw ex;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("autopilotRunId", runId);
        out.put("status", "RUNNING");
        out.put("trigger", trigger);
        return out;
    }

    private void runGuarded(long runId, String trigger, AutopilotRepository.Config config) {
        try {
            runOnce(runId, trigger, config);
        } catch (RuntimeException ex) {
            log.warn("自动寻优 #{} 失败：{}", runId, ex.toString());
            repository.finishRun(runId, "FAILED", 0, 0, null, null,
                    ex.getMessage() == null ? ex.toString() : ex.getMessage());
        } finally {
            running.set(false);
        }
    }

    private void runOnce(long runId, String trigger, AutopilotRepository.Config config) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("trigger", trigger);
        detail.put("config", configMap(config));

        if (backtestRepository.countActive() > 0) {
            repository.finishRun(runId, "SKIPPED", 0, 0, toJson(detail), "已有回测批次在跑，本次跳过（不推进排期）", null);
            log.info("自动寻优 #{} 跳过：已有回测在跑", runId);
            return;
        }

        String label = "autopilot-" + LocalDate.now(ZONE) + "-" + runId;
        // 参数范围用自动寻优自己的低风险网格（见 defaultRanges()），不再用回测服务默认的 648 组
        long backtestRunId = backtestService.submit(new BacktestRequest(null, config.bar(), null, null,
                config.coinLimit(), config.combos(), null, null, null, null, null, null, label, null,
                defaultRanges()));
        repository.attachBacktest(runId, backtestRunId);
        detail.put("backtestRunId", backtestRunId);

        String status = awaitBacktest(backtestRunId, detail);
        if (!"DONE".equals(status)) {
            repository.finishRun(runId, "FAILED", 0, 0, toJson(detail), "回测未正常完成：" + status, null);
            return;
        }

        Map<String, Integer> verdicts = backtestRepository.countByVerdict(backtestRunId);
        detail.put("verdicts", verdicts);
        Long candidateId = backtestRepository.findTopCandidateId(backtestRunId);
        if (candidateId == null) {
            repository.finishRun(runId, "DONE", 0, 0, toJson(detail), "回测无 CANDIDATE 结果，本次不提升", null);
            log.info("自动寻优 #{}：回测 {} 无 CANDIDATE（{}），不提升", runId, backtestRunId, verdicts);
            return;
        }
        detail.put("candidateResultId", candidateId);

        Long strategyId = null;
        if (config.autoPromote()) {
            String name = "auto-" + LocalDate.now(ZONE).toString().replace("-", "") + "-run" + backtestRunId;
            Map<String, Object> strategy = backtestService.promote(backtestRunId, candidateId, name,
                    "自动寻优提升（autopilot run " + runId + "）");
            if (strategy != null && strategy.get("id") instanceof Number n) {
                strategyId = n.longValue();
                repository.attachStrategy(runId, strategyId);
                detail.put("strategyId", strategyId);
                detail.put("strategyName", strategy.get("name"));
            }
        }

        int shadowOpened = 0;
        if (config.autoShadow()) {
            try {
                ShadowEngine.TickResult tick = shadowEngine.tick();
                shadowOpened = tick.opened();
                Map<String, Object> shadow = new LinkedHashMap<>();
                shadow.put("opened", tick.opened());
                shadow.put("layered", tick.layered());
                shadow.put("closed", tick.closed());
                shadow.put("strategies", tick.strategies());
                shadow.put("skipped", tick.skipped());
                shadow.put("note", tick.note());
                detail.put("shadowTick", shadow);
            } catch (RuntimeException ex) {
                detail.put("shadowError", ex.getMessage());
                log.warn("自动寻优 #{}：影子 tick 失败 {}", runId, ex.toString());
            }
        }

        int realOpened = 0;
        if (config.autoReal() && strategyId != null) {
            realOpened = placeRealOrders(strategyId, config.maxRealOrders(), detail);
        }

        repository.finishRun(runId, "DONE", shadowOpened, realOpened, toJson(detail),
                "候选 " + candidateId + (strategyId == null ? "，未提升" : "，策略 " + strategyId), null);
        log.info("自动寻优 #{} 完成：回测 {} 候选 {} 策略 {} 影子开仓 {} 真实开仓 {}", runId, backtestRunId,
                candidateId, strategyId, shadowOpened, realOpened);
    }

    /** 轮询回测状态直到终态；超时则取消该批次。返回终态字符串（超时返回 TIMEOUT）。 */
    private String awaitBacktest(long backtestRunId, Map<String, Object> detail) {
        long deadline = System.currentTimeMillis() + Math.max(1, maxRuntimeMinutes) * 60_000L;
        String status;
        while (true) {
            status = backtestRepository.statusOf(backtestRunId);
            if (status == null || (!"PENDING".equals(status) && !"RUNNING".equals(status))) {
                return status == null ? "MISSING" : status;
            }
            if (System.currentTimeMillis() > deadline) {
                try {
                    backtestService.cancel(backtestRunId);
                } catch (RuntimeException ex) {
                    log.warn("回测 {} 取消失败：{}", backtestRunId, ex.toString());
                }
                detail.put("timeoutMinutes", maxRuntimeMinutes);
                return "TIMEOUT";
            }
            try {
                Thread.sleep(Math.max(500L, pollIntervalMs));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return "INTERRUPTED";
            }
        }
    }

    // ------------------------------------------------------------ 真实单

    /**
     * 自动真实开仓：只开首层（最低可开张数），任一条闸门失败即整批跳过。
     *
     * <p>B1 口径：真实单是<b>探针单</b> —— 名义 = minSz × 一张面值（BTC 约 7U），而影子按目标名义
     * （保证金 × 杠杆）下单，两者名义天然差一到两个数量级。双轨比对因此只看方向、价格与时机，
     * 数量差异记 informational，不作为降级依据（要按名义对齐，得先有真实侧加仓/止盈闭环）。</p>
     *
     * @return 实际下单笔数
     */
    private int placeRealOrders(long strategyId, int maxOrders, Map<String, Object> detail) {
        List<Map<String, Object>> placed = new ArrayList<>();
        if (!properties.strategy().trading().enabled()) {
            detail.put("realSkip", "okx.strategy.trading.enabled=false");
            return 0;
        }
        GateReport report;
        try {
            report = liveTradingService.report();
        } catch (RuntimeException ex) {
            detail.put("realSkip", "门禁检查失败，fail-closed：" + ex.getMessage());
            return 0;
        }
        if (!TradingModeHolder.REAL.equals(report.mode())) {
            detail.put("realSkip", "交易模式不是 REAL：" + report.mode());
            return 0;
        }
        if (!report.liveAllowed()) {
            detail.put("realSkip", "门禁未通过：" + String.join(" | ", report.blockers()));
            return 0;
        }

        double cap = properties.strategy().trading().maxDailyNotionalUsd();
        double used = repository.realNotionalTodayUsd();
        double remaining = cap - used;
        if (remaining <= 0d) {
            detail.put("realSkip", String.format(java.util.Locale.ROOT, "当日真实名义已用尽：%.2f / %.2f USD", used, cap));
            return 0;
        }

        Set<String> held;
        try {
            held = heldInstIds();
        } catch (RuntimeException ex) {
            detail.put("realSkip", "读取交易所持仓失败，fail-closed：" + ex.getMessage());
            return 0;
        }

        Map<String, Object> strategy = backtestRepository.findStrategy(strategyId);
        if (strategy == null) {
            detail.put("realSkip", "策略 " + strategyId + " 不存在");
            return 0;
        }
        List<String> instIds = instIdsOf(strategy.get("universe"));
        if (instIds.isEmpty()) {
            detail.put("realSkip", "策略 universe 为空，无可下币种");
            return 0;
        }
        String side;
        String posSide;
        double leverage;
        try {
            JsonNode params = objectMapper.readTree(String.valueOf(strategy.get("params")));
            boolean longSide = !StrategyParams.SHORT.equalsIgnoreCase(params.path("side").asText("long"));
            side = longSide ? "buy" : "sell";
            posSide = longSide ? StrategyParams.LONG : StrategyParams.SHORT;
            // 探针单的实际占用 = 名义 ÷ 杠杆；缺参数时按 1 倍（只会更保守），别让门禁按 0 保证金放行。
            leverage = Math.max(1d, params.path("leverage").asDouble(1d));
        } catch (Exception ex) {
            detail.put("realSkip", "策略参数不可解析，fail-closed：" + ex.getMessage());
            return 0;
        }

        for (String instId : instIds) {
            if (placed.size() >= maxOrders) {
                break;
            }
            if (held.contains(instId)) {
                continue;
            }
            MinOrderRow minOrder = shadowRepository.findMinOrder(instId);
            if (!ShadowEngine.usable(minOrder)) {
                continue;
            }
            double sz = minOrder.minSz();
            double notional = minOrder.notionalPerContractUsd() * sz;
            if (notional > remaining) {
                continue;
            }
            try {
                Map<String, Object> result = liveTradingService.placeOrder(new LiveOrderRequest(instId, side, posSide,
                        sz, "market", null, null, Boolean.FALSE, LiveTradingService.CONFIRM_REAL, leverage));
                remaining -= notional;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("instId", instId);
                row.put("side", side);
                row.put("sz", sz);
                row.put("notionalUsd", notional);
                row.put("ordId", result == null ? null : result.get("ordId"));
                row.put("sCode", result == null ? null : result.get("sCode"));
                placed.add(row);
            } catch (RuntimeException ex) {
                detail.put("realError", instId + " -> " + ex.getMessage());
                log.warn("自动真实下单失败（{}），停止本批：{}", instId, ex.toString());
                break;
            }
        }
        detail.put("realOrders", placed);
        detail.put("realDailyCapUsd", cap);
        detail.put("realDailyUsedUsd", used);
        return placed.size();
    }

    private Set<String> heldInstIds() {
        Set<String> held = new HashSet<>();
        for (JsonNode node : tradeClient.positions("SWAP")) {
            String instId = node.path("instId").asText("");
            double pos = node.path("pos").asDouble(0d);
            if (!instId.isEmpty() && Math.abs(pos) > 0d) {
                held.add(instId);
            }
        }
        return held;
    }

    private List<String> instIdsOf(Object universe) {
        if (universe == null) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(String.valueOf(universe));
            List<String> out = new ArrayList<>();
            for (JsonNode id : node.path("instIds")) {
                if (!id.asText("").isBlank()) {
                    out.add(id.asText());
                }
            }
            return out;
        } catch (Exception ex) {
            log.warn("universe 不可解析：{}", ex.toString());
            return List.of();
        }
    }

    // ------------------------------------------------------------ 序列化

    private String toJson(Map<String, Object> detail) {
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (Exception ex) {
            return "{\"error\":\"detail serialization failed\"}";
        }
    }

    static Map<String, Object> configMap(AutopilotRepository.Config config) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", config.enabled());
        out.put("intervalDays", config.intervalDays());
        out.put("runAt", config.runAt());
        out.put("bar", config.bar());
        out.put("coinLimit", config.coinLimit());
        out.put("combos", config.combos());
        out.put("autoPromote", config.autoPromote());
        out.put("autoShadow", config.autoShadow());
        out.put("autoReal", config.autoReal());
        out.put("orderType", orderTypeOf(config.autoShadow(), config.autoReal()));
        out.put("maxRealOrders", config.maxRealOrders());
        out.put("updatedBy", config.updatedBy());
        out.put("updatedAt", config.updatedAt() == null ? null : config.updatedAt().toString());
        return out;
    }

    static Map<String, Object> runMap(AutopilotRunRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("trigger", row.trigger());
        out.put("status", row.status());
        out.put("backtestRunId", row.backtestRunId());
        out.put("strategyId", row.strategyId());
        out.put("shadowOpened", row.shadowOpened());
        out.put("realOpened", row.realOpened());
        out.put("detail", row.detail());
        out.put("note", row.note());
        out.put("error", row.error());
        out.put("startedAt", row.startedAt() == null ? null : row.startedAt().toString());
        out.put("finishedAt", row.finishedAt() == null ? null : row.finishedAt().toString());
        return out;
    }

    private Map<String, Object> tradingMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        String mode = "UNKNOWN";
        boolean liveAllowed = false;
        List<String> blockers = List.of();
        try {
            GateReport report = liveTradingService.report();
            mode = report.mode();
            liveAllowed = report.liveAllowed();
            blockers = report.blockers();
        } catch (RuntimeException ex) {
            out.put("error", ex.getMessage());
        }
        out.put("mode", mode);
        out.put("liveAllowed", liveAllowed);
        out.put("blockers", blockers);
        out.put("tradingEnabled", properties.strategy().trading().enabled());
        out.put("realReady", TradingModeHolder.REAL.equals(mode) && liveAllowed);
        out.put("dailyCapUsd", properties.strategy().trading().maxDailyNotionalUsd());
        try {
            out.put("dailyUsedUsd", repository.realNotionalTodayUsd());
        } catch (RuntimeException ex) {
            log.warn("今日真实下单名义额读取失败：{}", ex.toString());
            out.put("dailyUsedUsd", null);
        }
        return out;
    }
}
