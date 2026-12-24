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
import com.okexalpha.domain.BacktestRunRow;
import com.okexalpha.domain.Bar;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.error.ConflictException;
import com.okexalpha.repository.AutopilotRepository;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.BacktestService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.LiveTradingService;
import com.okexalpha.service.strategy.live.RealAccountSource;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.strategy.engine.BotMode;
import com.okexalpha.strategy.engine.ParamPresets;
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
 * <p>实盘口径：每一步都是<b>官方合约马丁机器人</b>（tradingBot/dca，algoOrdType=contract_dca），
 * 首单保证金取平台最小下单名义 ÷ 杠杆（不低于 2U），加仓触发 / 止盈 / 止损 / 仓位生命周期全部由
 * 交易所托管；同名币已有机器人（{@code /dca/ongoing-list}）时跳过，避免同币重复建仓。</p>
 *
 * <p>参数范围：{@code preset} 决定遍历哪一份范围（{@code default} / 保守 / 均衡 / 激进 /
 * {@code okx_dca} / {@code all}），{@code all} 会逐一遍历并取第一个出 CANDIDATE 的批次。</p>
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
     * 每个币至少要分到这么多预算，否则这套马丁在共享账户里根本摆不开。
     * 平台最小首层保证金是 2U（ShadowSizing.MIN_DCA_INIT_MARGIN_USD，实测 1U 会被 OKX 拒），
     * 按 BacktestService.DEFAULT_ACCOUNT_LAYERS=8 层的最低配置算 = 16U，向上取 20U。
     * 用途：把配置里的 coinLimit 夹到真实权益能负担的币数，避免「600 币 × 867.9U = 每币 1.45U」这种
     * 结构性摆不开的批次整批判 INSUFFICIENT/REJECT。
     */
    public static final double MIN_PER_COIN_BUDGET_USD = 20d;
    /**
     * 单批真实下单笔数的护栏：真正限制金额的是日名义额上限与「已有持仓不叠加」，
     * 笔数上限只防手滑填出天文数字。
     */
    public static final int MAX_REAL_ORDERS = 500;

    /** 连续这么多笔真实下单失败就熔断本批（单笔失败只跳过该笔）。 */
    static final int MAX_REAL_ORDER_FAILURES = 3;
    /** SKIPPED 后的重试冷却：避免回测长时间占位时每分钟插一条跳过记录。 */
    static final long SKIP_RETRY_COOLDOWN_MS = 10 * 60_000L;

    private final AutopilotRepository repository;
    private final BacktestRepository backtestRepository;
    private final BacktestService backtestService;
    private final ShadowEngine shadowEngine;
    private final ShadowRepository shadowRepository;
    private final LiveTradingService liveTradingService;
    private final MartingaleBotService martingaleBotService;
    private final OkxTradeClient tradeClient;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final Executor executor;
    /** 真实账户权益：回测的共享账户口径必须用这个，不能用「首层保证金 × 8 层 × 币数」推导。 */
    private final RealAccountSource realAccountSource;

    /** 进程内幂等位：scheduledTick 与手动运行互斥（DB 侧还有 hasRunningRun 兜底）。 */
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Value("${okx.strategy.autopilot.max-runtime-minutes:180}")
    private int maxRuntimeMinutes = 180;

    @Value("${okx.strategy.autopilot.poll-interval-ms:5000}")
    private long pollIntervalMs = 5000L;

    public AutopilotService(AutopilotRepository repository, BacktestRepository backtestRepository,
            BacktestService backtestService, ShadowEngine shadowEngine, ShadowRepository shadowRepository,
            LiveTradingService liveTradingService, MartingaleBotService martingaleBotService,
            OkxTradeClient tradeClient, OkxProperties properties,
            ObjectMapper objectMapper, @Qualifier("autopilotExecutor") Executor executor,
            RealAccountSource realAccountSource) {
        this.repository = repository;
        this.backtestRepository = backtestRepository;
        this.backtestService = backtestService;
        this.shadowEngine = shadowEngine;
        this.shadowRepository = shadowRepository;
        this.liveTradingService = liveTradingService;
        this.martingaleBotService = martingaleBotService;
        this.tradeClient = tradeClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.executor = executor;
        this.realAccountSource = realAccountSource;
    }

    /**
     * 回测的共享账户权益：必须取真实账户，不能用「首层保证金 × 8 层 × 币数」推导。
     *
     * <p>推导口径在实测里给出 444000U（100U 首层 × 8 层 × 555 币），而真实权益 867.9U、真实单币投入
     * 2~98U，差 511 倍：每币预算被放大成 800U 之后，加仓闸门几乎永不触发，回测里能加到 8 层的组合到了
     * 真实账户一层都开不出来。取不到权益时整批跳过，宁可不跑也不要用一个虚构的账户规模去选策略。</p>
     */
    private double realEquityUsdOrZero() {
        try {
            RealAccountSource.Funds funds = realAccountSource.funds();
            if (funds != null && funds.available() && funds.equityUsd() > 0d) {
                return funds.equityUsd();
            }
            log.warn("自动寻优：真实账户权益不可用（{}），本批不提交回测",
                    funds == null ? "null" : funds.note());
            return 0d;
        } catch (RuntimeException ex) {
            log.warn("自动寻优：读取真实账户权益失败 {}", ex.toString());
            return 0d;
        }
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
        out.put("presetRanges", presetRangesMap());
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("dueAt", Instant.ofEpochMilli(dueAt).atZone(ZONE).toString());
        schedule.put("dueAtMs", dueAt);
        schedule.put("isDue", config.enabled() && now >= dueAt);
        schedule.put("zone", ZONE.getId());
        out.put("schedule", schedule);
        out.put("lastRun", last == null ? null : runSummary(last));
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
                merged.autoShadow(), merged.autoReal(), merged.maxRealOrders(), merged.preset(), actor, null,
                merged.paramRanges()));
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
        List<Map<String, Object>> items = new ArrayList<>();
        for (AutopilotRunRow row : repository.listRuns(limit, offset)) {
            items.add(runSummary(row));
        }
        out.put("items", items);
        return out;
    }

    /** 单条寻优记录的结构化明细：配置、各预设批次、回测进度、候选/判定、提升与开单结果。 */
    public Map<String, Object> detail(long runId) {
        AutopilotRunRow row = repository.findRun(runId);
        if (row == null) {
            throw new NotFoundException("autopilot run not found: " + runId);
        }
        Map<String, Object> out = runSummary(row);
        Map<String, Object> detail = parseDetail(row.detail());
        List<Map<String, Object>> batches = batchesOf(row, detail);
        detail.put("batches", batches);
        out.put("detail", detail);

        Map<String, Object> strategy = new LinkedHashMap<>();
        strategy.put("id", row.strategyId());
        strategy.put("name", detail.get("strategyName"));
        out.put("strategy", row.strategyId() == null ? null : strategy);

        List<String> blocking = new ArrayList<>();
        Object blocked = detail.get("blockedReason");
        if (blocked != null && !String.valueOf(blocked).isBlank()) {
            blocking.add(String.valueOf(blocked));
        }
        Object error = row.error();
        if (error != null && !String.valueOf(error).isBlank()) {
            blocking.add(String.valueOf(error));
        }
        out.put("blockedReasons", blocking);
        Object inferredCandidate = detail.get("candidateResultId");
        if (inferredCandidate == null) {
            for (Map<String, Object> batch : batches) {
                if (batch.get("candidateResultId") != null) {
                    inferredCandidate = batch.get("candidateResultId");
                    break;
                }
            }
        }
        out.put("candidateResultId", inferredCandidate);
        out.put("chosenPreset", detail.get("chosenPreset"));
        out.put("config", detail.get("config"));
        out.put("shadowOpened", row.shadowOpened());
        out.put("realOpened", row.realOpened());
        out.put("note", row.note());
        out.put("error", row.error());
        out.put("detailAvailable", !detail.isEmpty());
        return out;
    }

    // ------------------------------------------------------------ 配置合并与校验

    /** 页面提交的部分配置（null = 保持原值）。 */
    public record ConfigUpdate(Boolean enabled, Integer intervalDays, String runAt, String bar, Integer coinLimit,
            Integer combos, Boolean autoPromote, Boolean autoShadow, Boolean autoReal, Integer maxRealOrders,
            String preset, String actor, ParamRanges paramRanges) {

        /** 旧 12 参构造（等价 paramRanges = null，保持原值），单测与旧调用方沿用。 */
        public ConfigUpdate(Boolean enabled, Integer intervalDays, String runAt, String bar, Integer coinLimit,
                Integer combos, Boolean autoPromote, Boolean autoShadow, Boolean autoReal, Integer maxRealOrders,
                String preset, String actor) {
            this(enabled, intervalDays, runAt, bar, coinLimit, combos, autoPromote, autoShadow, autoReal,
                    maxRealOrders, preset, actor, null);
        }
    }

    /**
     * 预设 key 的合法取值：{@code default}（内置低杠杆浅层网格）+ {@link ParamPresets} 目录里的
     * {@code conservative / balanced / aggressive / okx_dca}，外加 {@code all}（逐一遍历全部预设）。
     */
    public static java.util.List<String> presetKeys() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        keys.add(AutopilotRepository.DEFAULT_PRESET);
        ParamPresets.catalog().forEach(p -> keys.add(p.key()));
        keys.add("all");
        return java.util.List.copyOf(keys);
    }

    /**
     * 本次要遍历的预设 key（有序，含实际要提交的回测批次）。
     *
     * <p>{@code all} 展开成「默认 + 目录里每个预设」，其余 key 原样返回一个元素。
     * 这样 runOnce 只按列表循环，不需要在多处判分支。</p>
     */
    public static java.util.List<String> presetsToRun(String preset) {
        String key = preset == null || preset.isBlank() ? AutopilotRepository.DEFAULT_PRESET : preset.trim();
        if ("all".equalsIgnoreCase(key)) {
            java.util.List<String> keys = new java.util.ArrayList<>(presetKeys());
            keys.remove("all");
            return java.util.List.copyOf(keys);
        }
        return java.util.List.of(key);
    }

    /** 预设 key → 该批回测用的参数范围；未知 key 抛 400（由 merge 拦住，这里再兜一次）。 */
    public static ParamRanges rangesOfPreset(String preset) {
        String key = preset == null || preset.isBlank() ? AutopilotRepository.DEFAULT_PRESET : preset.trim();
        if (AutopilotRepository.DEFAULT_PRESET.equalsIgnoreCase(key)) {
            return defaultRanges();
        }
        ParamPresets hit = ParamPresets.byKey(key);
        if (hit == null) {
            throw new BadRequestException("未知的参数范围预设：" + key + "（可选：" + String.join("/", presetKeys()) + "）");
        }
        return hit.ranges();
    }

    /**
     * 预设内置范围 + 自定义四维范围（杠杆 / 最大层数 / 层间距 / 金额倍率）。
     *
     * <p>只覆盖四维：止盈/止损/方向始终沿用预设（页面只暴露四维，组合数 = 四维取值数 × 预设 TP/SL/方向）。
     * custom 里某一维为 null 时该维沿用预设。</p>
     */
    public static ParamRanges rangesOfPreset(String preset, ParamRanges custom) {
        ParamRanges base = rangesOfPreset(preset);
        if (custom == null) {
            return base;
        }
        return new ParamRanges(
                custom.leverage() != null ? custom.leverage() : base.leverage(),
                custom.maxLayers() != null ? custom.maxLayers() : base.maxLayers(),
                custom.layerStepPct() != null ? custom.layerStepPct() : base.layerStepPct(),
                custom.layerScale() != null ? custom.layerScale() : base.layerScale(),
                base.takeProfitPct(), base.stopLossPct(), base.sides());
    }

    /**
     * 归一化并校验自定义四维范围：只保留四维（TP/SL/sides 置 null，运行时从预设取）；
     * 四维全空、与预设内置四维完全相同、或 preset=all（逐一遍历各预设内置范围）时返回 null（等价无自定义）。
     */
    static ParamRanges normalizeCustomRanges(String preset, ParamRanges custom) {
        if (custom == null || "all".equalsIgnoreCase(preset)) {
            return null;
        }
        ParamRanges four = new ParamRanges(custom.leverage(), custom.maxLayers(), custom.layerStepPct(),
                custom.layerScale(), null, null, null);
        if (four.leverage() == null && four.maxLayers() == null && four.layerStepPct() == null
                && four.layerScale() == null) {
            return null;
        }
        try {
            four.validate();
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException(ex.getMessage());
        }
        ParamRanges base = rangesOfPreset(preset);
        if (java.util.Objects.equals(four.leverage(), base.leverage())
                && java.util.Objects.equals(four.maxLayers(), base.maxLayers())
                && java.util.Objects.equals(four.layerStepPct(), base.layerStepPct())
                && java.util.Objects.equals(four.layerScale(), base.layerScale())) {
            return null;
        }
        return four;
    }

    /** 预设 key → 该批回测的策略形态（okx_dca 走官方合约马丁机器人口径，其余按本地回放）。 */
    public static BotMode botOfPreset(String preset) {
        String key = preset == null ? "" : preset.trim();
        if (AutopilotRepository.DEFAULT_PRESET.equalsIgnoreCase(key)) {
            return BotMode.LOCAL;
        }
        ParamPresets hit = ParamPresets.byKey(key);
        return hit == null ? BotMode.LOCAL : hit.bot();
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
        String preset = update.preset() == null || update.preset().isBlank()
                ? current.preset()
                : update.preset().trim().toLowerCase(java.util.Locale.ROOT);
        if (preset == null || preset.isBlank()) {
            preset = AutopilotRepository.DEFAULT_PRESET;
        }
        if (!presetKeys().contains(preset)) {
            throw new BadRequestException("preset 必须是 " + String.join("/", presetKeys()) + "，收到：" + preset);
        }
        ParamRanges paramRanges = normalizeCustomRanges(preset,
                update.paramRanges() != null ? update.paramRanges() : current.paramRanges());
        return new AutopilotRepository.Config(enabled, intervalDays, runAt, bar, coinLimit, combos, autoPromote,
                autoShadow, autoReal, maxRealOrders, preset, current.updatedBy(), current.updatedAt(), paramRanges);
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
            repository.finishRun(runId, "FAILED", 0, 0, null, null, "提交执行失败：" + ex.getMessage(), "ERROR");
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
                    ex.getMessage() == null ? ex.toString() : ex.getMessage(), "ERROR");
        } finally {
            running.set(false);
        }
    }

    private void runOnce(long runId, String trigger, AutopilotRepository.Config config) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("trigger", trigger);
        detail.put("config", configMap(config));

        if (backtestRepository.countActive() > 0) {
            repository.finishRun(runId, "SKIPPED", 0, 0, toJson(detail), "已有回测批次在跑，本次跳过（不推进排期）", null, "SKIPPED");
            log.info("自动寻优 #{} 跳过：已有回测在跑", runId);
            return;
        }

        String label = "autopilot-" + LocalDate.now(ZONE) + "-" + runId;
        // 一个预设一批回测：配置的 preset=all 时逐一遍历（default → 保守 → 均衡 → 激进 → OKX 合约马丁）。
        // minLotOnly=true：回测开仓口径与真实单一致（每层只开平台最小张数），筛出来的策略才可直接影子/实盘；
        // bot=contract_dca 的预设还会把加仓口径切到首层等差（与官方机器人、影子引擎一致）。
        // 账户权益先行：取不到就不提交回测，避免用虚构权益选出「纸上 8 层」的组合。
        double accountCapitalUsd = realEquityUsdOrZero();
        if (!(accountCapitalUsd > 0d)) {
            repository.finishRun(runId, "SKIPPED", 0, 0, toJson(detail),
                    "读不到真实账户权益，本次不跑回测（共享账户口径无法确定）", null, "SKIPPED");
            log.warn("自动寻优 #{} 跳过：真实账户权益不可用", runId);
            return;
        }
        detail.put("accountCapitalUsd", Math.round(accountCapitalUsd * 100d) / 100d);

        // 币数必须与真实权益匹配：共享账户按币数均分，600 币 × 867.9U 等于每币 1.45U，
        // 连平台最小一手都开不出来（minLot 口径下首层保证金恒 >= 2U），整批只会出 INSUFFICIENT。
        // 这里按「每币至少够 8 层最小保证金」倒推可负担币数，把 coinLimit 夹到真实容量上。
        int desiredCoins = Math.max(1, config.coinLimit());
        int affordableCoins = (int) Math.floor(accountCapitalUsd * 0.95d / MIN_PER_COIN_BUDGET_USD);
        int coinLimit = Math.max(1, Math.min(desiredCoins, Math.max(1, affordableCoins)));
        if (coinLimit < desiredCoins) {
            log.warn("自动寻优 #{} 币数从配置的 {} 夹到 {}：账户权益 {}U 只够每币 {}U（每币最少 {}U）",
                    runId, desiredCoins, coinLimit, Math.round(accountCapitalUsd * 100d) / 100d,
                    Math.round(accountCapitalUsd / coinLimit * 100d) / 100d, MIN_PER_COIN_BUDGET_USD);
        }
        detail.put("coinLimitRequested", desiredCoins);
        detail.put("coinLimit", coinLimit);
        detail.put("perCoinBudgetUsd", Math.round(accountCapitalUsd / coinLimit * 100d) / 100d);

        List<String> presets = presetsToRun(config.preset());
        detail.put("presets", presets);
        List<Map<String, Object>> batches = new ArrayList<>();
        Long backtestRunId = null;
        Long candidateId = null;
        String chosenPreset = null;
        String failedStatus = null;
        for (String preset : presets) {
            ParamRanges ranges;
            try {
                ranges = rangesOfPreset(preset, config.paramRanges());
            } catch (BadRequestException ex) {
                Map<String, Object> bad = new LinkedHashMap<>();
                bad.put("preset", preset);
                bad.put("error", ex.getMessage());
                batches.add(bad);
                continue;
            }
            BotMode bot = botOfPreset(preset);
            long btRunId = backtestService.submit(new BacktestRequest(null, config.bar(), null, null,
                    coinLimit, config.combos(), null, null, accountCapitalUsd, null, null, null,
                    label + "-" + preset, null, ranges, Boolean.TRUE, bot.name()));
            Map<String, Object> batch = new LinkedHashMap<>();
            batch.put("preset", preset);
            batch.put("bot", bot.name());
            batch.put("paramRanges", ranges);
            batch.put("backtestRunId", btRunId);
            batches.add(batch);
            // 执行记录只有一个 backtest_run_id 列：先挂第一个批次，选出冠军后再改挂冠军批次
            if (backtestRunId == null) {
                backtestRunId = btRunId;
                repository.attachBacktest(runId, btRunId);
                detail.put("backtestRunId", btRunId);
            }
            String status = awaitBacktest(runId, btRunId, preset, presets.size(), presets.indexOf(preset), detail);
            batch.put("status", status);
            if (!"DONE".equals(status)) {
                if (failedStatus == null) {
                    failedStatus = status;
                }
                continue;
            }
            Map<String, Integer> verdicts = backtestRepository.countByVerdict(btRunId);
            batch.put("verdicts", verdicts);
            Long candidate = backtestRepository.findTopCandidateId(btRunId);
            batch.put("candidateResultId", candidate);
            // 按预设顺序取第一个出 CANDIDATE 的批次（保守在前，天然偏向低风险档）
            if (candidate != null && candidateId == null) {
                candidateId = candidate;
                backtestRunId = btRunId;
                chosenPreset = preset;
            }
        }
        detail.put("batches", batches);

        if (candidateId == null) {
            if (backtestRunId == null) {
                repository.finishRun(runId, "FAILED", 0, 0, toJson(detail),
                        failedStatus == null ? "没有可执行的参数范围预设" : "回测未正常完成：" + failedStatus, null, "ERROR");
                return;
            }
            String why = failedStatus == null ? "回测无 CANDIDATE 结果，本次不提升" : "回测未正常完成：" + failedStatus;
            repository.finishRun(runId, "DONE", 0, 0, toJson(detail), why + "（遍历 " + presets.size() + " 个预设）", null,
                    failedStatus == null ? "NO_CANDIDATE" : "ERROR");
            log.info("自动寻优 #{}：{} 个预设均无 CANDIDATE（{}），不提升", runId, presets.size(), batches);
            return;
        }
        detail.put("candidateResultId", candidateId);
        detail.put("chosenPreset", chosenPreset);
        repository.attachBacktest(runId, backtestRunId);

        Long strategyId = null;
        if (config.autoPromote()) {
            String name = "auto-" + LocalDate.now(ZONE).toString().replace("-", "") + "-run" + backtestRunId;
            try {
                Map<String, Object> strategy = backtestService.promote(backtestRunId, candidateId, name,
                        "自动寻优提升（autopilot run " + runId + (chosenPreset == null ? "" : "，preset " + chosenPreset) + "）");
                if (strategy != null && strategy.get("id") instanceof Number n) {
                    strategyId = n.longValue();
                    repository.attachStrategy(runId, strategyId);
                    detail.put("strategyId", strategyId);
                    detail.put("strategyName", strategy.get("name"));
                }
            } catch (BadRequestException ex) {
                // 回测本身成功、候选也被打出，只是保护性提升闸门（如 OOS 回撤 > 15%）拦下：
                // 这不是执行失败，记 DONE + BLOCKED_BY_RISK，保留原因供历史查询。
                detail.put("blockedReason", ex.getMessage());
                repository.finishRun(runId, "DONE", 0, 0, toJson(detail), "候选 " + candidateId + " 被风控闸门拦下，未提升",
                        null, "BLOCKED_BY_RISK");
                log.info("自动寻优 #{} 完成但被提升闸门拦下：{}", runId, ex.getMessage());
                return;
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
                "候选 " + candidateId + (strategyId == null ? "，未提升" : "，策略 " + strategyId), null,
                strategyId == null ? "NO_CANDIDATE" : "PROMOTED");
        log.info("自动寻优 #{} 完成：回测 {} 候选 {} 策略 {} 影子开仓 {} 真实开仓 {}", runId, backtestRunId,
                candidateId, strategyId, shadowOpened, realOpened);
    }

    /**
     * 轮询回测状态直到终态；超时则取消该批次。返回终态字符串（超时返回 TIMEOUT）。
     * 每轮同时刷新寻优记录的进度快照：页面不直接扫 detail，只读 progress 字段与最近更新时间。
     */
    private String awaitBacktest(long autopilotRunId, long backtestRunId, String preset, int presetCount,
            int presetIndex, Map<String, Object> detail) {
        long deadline = System.currentTimeMillis() + Math.max(1, maxRuntimeMinutes) * 60_000L;
        String status;
        long startedAt = System.currentTimeMillis();
        String lastSnapshot = null;
        String lastHash = null;
        while (true) {
            BacktestRunRow bt = backtestRepository.findRun(backtestRunId);
            status = bt == null ? null : bt.status();
            if (bt != null) {
                String snapshot = progressDetail(bt, preset, presetIndex, presetCount, startedAt);
                String hash = sha256(snapshot);
                if (!hash.equals(lastHash)) {
                    lastHash = hash;
                    lastSnapshot = snapshot;
                    repository.updateProgress(autopilotRunId, progressPercent(bt, presetIndex, presetCount),
                            bt.phase(), snapshot);
                }
            }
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

    /** 当前批次占比：粗筛占 70%，精调占剩余 30%；多预设按批次数均分。 */
    static int progressPercent(BacktestRunRow run, int presetIndex, int presetCount) {
        if (run == null) {
            return 0;
        }
        int count = Math.max(1, presetCount);
        int index = Math.max(0, Math.min(presetIndex, count - 1));
        double phasePct;
        String phase = run.phase() == null ? "" : run.phase().toUpperCase(java.util.Locale.ROOT);
        if ("REFINE".equals(phase)) {
            int total = Math.max(0, run.refineTotal());
            int done = Math.max(0, run.refineDone());
            phasePct = 70d + (total > 0 ? Math.min(1d, (double) done / total) : 0d) * 30d;
        } else {
            int total = Math.max(1, run.combosTotal());
            int done = Math.max(0, Math.min(total, run.combosDone()));
            phasePct = ((double) done / total) * 70d;
        }
        return Math.max(0, Math.min(100, (int) Math.round(((double) index + phasePct / 100d) / count * 100d)));
    }

    /** 进度快照：批内进度、已耗时、按最近 60 秒吞吐估算的剩余秒数（样本不足为 null）。 */
    static String progressDetail(BacktestRunRow run, String preset, int presetIndex, int presetCount, long batchStartedAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("preset", preset);
        out.put("presetIndex", presetIndex + 1);
        out.put("presetCount", presetCount);
        out.put("phase", run == null ? null : run.phase());
        out.put("status", run == null ? null : run.status());
        if (run != null) {
            int total = Math.max(0, run.refineTotal() > 0 ? run.refineTotal() : run.combosTotal());
            int done = run.refineTotal() > 0 ? run.refineDone() : run.combosDone();
            out.put("done", done);
            out.put("total", total);
            long elapsedMs = Math.max(0L, System.currentTimeMillis() - batchStartedAt);
            out.put("elapsedMs", elapsedMs);
            // 吞吐率只按「本批次已跑时长」算：没有历史样本就不给 ETA，避免第一秒的噪声造出假倒计时。
            Double eta = null;
            if (total > 0 && done > 0 && elapsedMs >= 5_000L) {
                double perUnit = (double) elapsedMs / done;
                eta = Math.max(0d, (total - done) * perUnit / 1000d);
            }
            out.put("etaSeconds", eta == null ? null : Math.round(eta));
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(out);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // ------------------------------------------------------------ 真实单

    /**
     * 自动真实开仓：逐币创建<b>官方合约马丁机器人</b>（tradingBot/dca，algoOrdType=contract_dca），
     * 任一条闸门失败即整批跳过。
     *
     * <p>口径：加仓触发、止盈、止损、仓位生命周期全部由交易所托管，本地不再 5 秒轮询盯价。
     * 首单保证金取「平台最小下单名义 ÷ 杠杆」与 2U 下限的大者（见 {@link MartingaleBotService}），
     * 影子侧同一策略也按平台最小张数开仓，因此双轨的名义差只有手续费/滑点的量级，
     * 不再是「只开首层、永不管理」的探针单。</p>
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
            held = new HashSet<>(heldInstIds());
        } catch (RuntimeException ex) {
            detail.put("realSkip", "读取交易所持仓失败，fail-closed：" + ex.getMessage());
            return 0;
        }
        // 官方马丁机器人不产生本地持仓，但同一个币同时存在两个机器人会重复加仓，
        // 所以必须在「已占用」里算上交易所正在跑的机器人。读失败只告警，不阻断整批。
        try {
            for (JsonNode node : martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)) {
                String runningInst = node.path("instId").asText("");
                if (!runningInst.isBlank()) {
                    held.add(runningInst);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("读取进行中的马丁机器人失败，本批可能重复建机器人：{}", ex.toString());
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
            // 机器人首单的实际占用 = 名义 ÷ 杠杆；缺参数时按 1 倍（只会更保守），别让门禁按 0 保证金放行。
            leverage = Math.max(1d, params.path("leverage").asDouble(1d));
        } catch (Exception ex) {
            detail.put("realSkip", "策略参数不可解析，fail-closed：" + ex.getMessage());
            return 0;
        }

        // 币本位合约（settleCcy 不是 USDT）要用对应币种做保证金：账户里没有那个币时交易所只会回
        // "All operations failed"，白白占掉一次失败计数甚至拖垮整批。先取一次账户币种，缺的直接跳过。
        Set<String> fundable = fundableCurrencies();
        List<String> skippedNoMargin = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (String instId : instIds) {
            if (placed.size() >= maxOrders || errors.size() >= MAX_REAL_ORDER_FAILURES) {
                break;
            }
            if (held.contains(instId)) {
                continue;
            }
            MinOrderRow minOrder = shadowRepository.findMinOrder(instId);
            if (!ShadowEngine.usable(minOrder)) {
                continue;
            }
            String settle = minOrder.settleCcy();
            if (settle != null && !settle.isBlank() && !"USDT".equalsIgnoreCase(settle)
                    && !fundable.contains(settle.toUpperCase(java.util.Locale.ROOT))) {
                skippedNoMargin.add(instId + "(" + settle + ")");
                continue;
            }
            // 先本地预演（不发单）拿到这个机器人的总投入名义，再决定要不要真的建。
            Map<String, Object> preview = martingaleBotService.preview(instId, strategyId, null);
            double notional = previewNotionalUsd(preview);
            if (notional <= 0d) {
                notional = minOrder.notionalPerContractUsd() * minOrder.minSz();
            }
            if (notional > remaining) {
                continue;
            }
            try {
                // 开官方「合约马丁机器人」（tradingBot/dca，algoOrdType=contract_dca）：
                // 加仓触发、止盈、止损全部由交易所托管，不再是「只开首层、永不管理」的探针单。
                Map<String, Object> bot = martingaleBotService.create(instId, strategyId, null);
                double investedNotional = asDouble(bot.get("notionalUsd"), notional);
                double investedMargin = asDouble(bot.get("investmentUsd"), investedNotional / Math.max(1d, leverage));
                remaining -= investedNotional;
                String algoId = bot.get("algoId") == null ? null : String.valueOf(bot.get("algoId"));
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("instId", instId);
                row.put("side", side);
                row.put("direction", posSide);
                row.put("algoId", algoId);
                row.put("investmentUsd", investedMargin);
                row.put("notionalUsd", investedNotional);
                row.put("sz", minOrder.minSz());
                row.put("botParams", bot.get("params"));
                placed.add(row);
                // 记一条真实下单审计流水：实盘日额度只认 reason LIKE 'LIVE_ORDER%' 的行。
                try {
                    shadowRepository.insertOrder(strategyId, instId, side, "market", minOrder.minSz(),
                            minOrder.refPx() == null ? 0d : minOrder.refPx(), investedNotional, "FILLED",
                            "LIVE_ORDER:BOT", System.currentTimeMillis());
                } catch (RuntimeException auditEx) {
                    log.warn("记录真实机器人审计流水失败（{}）：{}", instId, auditEx.toString());
                }
            } catch (RuntimeException ex) {
                // 单笔失败只跳过这一笔：早期版本在这里 break，于是一笔币本位合约（例如账户里没有
                // 对应币种保证金时 OKX 直接返回 "All operations failed"）就会让整批机器人建仓全部作废，
                // 后面 4 笔本来能下的也没下。连续失败仍要熔断，避免交易所整体异常时刷单。
                errors.add(instId + " -> " + ex.getMessage());
                log.warn("自动真实下单失败（{}），跳过该笔：{}", instId, ex.toString());
                if (errors.size() >= MAX_REAL_ORDER_FAILURES) {
                    detail.put("realSkip", "连续 " + errors.size() + " 笔下单失败，本批熔断");
                    break;
                }
            }
        }
        detail.put("realOrders", placed);
        if (!skippedNoMargin.isEmpty()) {
            detail.put("realSkippedNoMargin", skippedNoMargin);
        }
        if (!errors.isEmpty()) {
            detail.put("realErrors", errors);
        }
        detail.put("realDailyCapUsd", cap);
        detail.put("realDailyUsedUsd", used);
        return placed.size();
    }

    /** 从 {@link MartingaleBotService#preview} 的结果里取机器人总投入名义（params.notionalUsd）。 */
    @SuppressWarnings("unchecked")
    private static double previewNotionalUsd(Map<String, Object> preview) {
        if (preview == null) {
            return 0d;
        }
        Object params = preview.get("params");
        if (params instanceof Map<?, ?> map) {
            return asDouble(map.get("notionalUsd"), 0d);
        }
        return 0d;
    }

    private static double asDouble(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 账户里真正有可用余额的币种（大写），用于判断币本位合约能不能下。失败时返回空集合＝全部跳过。 */
    private Set<String> fundableCurrencies() {
        Set<String> ccys = new HashSet<>();
        try {
            for (JsonNode node : tradeClient.balance()) {
                for (JsonNode detail : node.path("details")) {
                    String ccy = detail.path("ccy").asText("").toUpperCase(java.util.Locale.ROOT);
                    double eq = detail.path("eq").asDouble(0d);
                    if (!ccy.isEmpty() && eq > 0d) {
                        ccys.add(ccy);
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("读取账户币种失败，本次不下币本位合约：{}", ex.toString());
        }
        return ccys;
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

    /** 每个可运行预设（不含 all）的完整参数范围：页面用来预填四维范围并计算组合数。 */
    static Map<String, ParamRanges> presetRangesMap() {
        Map<String, ParamRanges> out = new LinkedHashMap<>();
        for (String key : presetKeys()) {
            if (!"all".equals(key)) {
                out.put(key, rangesOfPreset(key));
            }
        }
        return out;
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
        out.put("preset", config.preset());
        out.put("paramRanges", config.paramRanges());
        out.put("presetOptions", presetKeys());
        out.put("updatedBy", config.updatedBy());
        out.put("updatedAt", config.updatedAt() == null ? null : config.updatedAt().toString());
        return out;
    }

    /** 列表行：不携带大段 detail，只给结果分类、进度与明细入口。 */
    Map<String, Object> runSummary(AutopilotRunRow row) {
        BacktestRunRow bt = row.backtestRunId() == null ? null : backtestRepository.findRun(row.backtestRunId());
        String outcome = outcomeOf(row, bt);
        String status = "BLOCKED_BY_RISK".equals(outcome) && bt != null && "DONE".equals(bt.status())
                ? "DONE" : row.status();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("trigger", row.trigger());
        out.put("status", status);
        out.put("storedStatus", row.status());
        out.put("outcome", outcome);
        out.put("backtestRunId", row.backtestRunId());
        out.put("strategyId", row.strategyId());
        out.put("shadowOpened", row.shadowOpened());
        out.put("realOpened", row.realOpened());
        out.put("note", row.note());
        out.put("error", row.error());
        out.put("startedAt", row.startedAt() == null ? null : row.startedAt().toString());
        out.put("finishedAt", row.finishedAt() == null ? null : row.finishedAt().toString());
        out.put("durationMs", durationMs(row));
        out.put("hasDetail", row.backtestRunId() != null || (row.detail() != null && !row.detail().isBlank()));
        out.put("progress", progressOf(row, bt, outcome));
        return out;
    }

    /**
     * 结果分类。旧记录没有 outcome 列：按状态、错误文本和关联回测动态还原，
     * 让 #82/#83 显示为「回测完成被风控拦下」而不是执行失败，#84 显示为被重启中断。
     */
    static String outcomeOf(AutopilotRunRow row, BacktestRunRow bt) {
        if (row.outcome() != null && !row.outcome().isBlank()) {
            return row.outcome();
        }
        String status = row.status() == null ? "" : row.status().toUpperCase(java.util.Locale.ROOT);
        if ("RUNNING".equals(status)) {
            return null;
        }
        if ("SKIPPED".equals(status)) {
            return "SKIPPED";
        }
        String err = row.error() == null ? "" : row.error();
        if ("FAILED".equals(status)) {
            if (err.contains("进程重启") || err.contains("被中断") || err.toLowerCase(java.util.Locale.ROOT).contains("interrupted")) {
                return "INTERRUPTED";
            }
            if (err.contains("超过提升上限") || err.contains("OOS 回撤")) {
                return "BLOCKED_BY_RISK";
            }
            return "ERROR";
        }
        if ("DONE".equals(status)) {
            if (row.strategyId() != null) {
                return "PROMOTED";
            }
            if (bt != null && "DONE".equals(bt.status()) && err.contains("超过提升上限")) {
                return "BLOCKED_BY_RISK";
            }
            return "NO_CANDIDATE";
        }
        return "ERROR";
    }

    private static long durationMs(AutopilotRunRow row) {
        if (row.startedAt() == null) {
            return 0L;
        }
        java.time.Instant end = row.finishedAt() != null ? row.finishedAt().toInstant() : java.time.Instant.now();
        return Math.max(0L, end.toEpochMilli() - row.startedAt().toInstant().toEpochMilli());
    }

    /** 进度：优先已落库的进度快照，其次按关联回测实时计算（兼容旧记录）。 */
    Map<String, Object> progressOf(AutopilotRunRow row, BacktestRunRow bt, String outcome) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (row.progressDetail() != null && !row.progressDetail().isBlank()) {
            snapshot = parseDetail(row.progressDetail());
        }
        out.put("preset", snapshot.get("preset"));
        out.put("presetIndex", snapshot.get("presetIndex"));
        out.put("presetCount", snapshot.get("presetCount"));
        out.put("phase", bt != null && bt.phase() != null ? bt.phase() : snapshot.get("phase"));
        out.put("status", bt != null ? bt.status() : snapshot.get("status"));
        out.put("coinDone", bt == null ? snapshot.get("coinDone") : bt.coinDone());
        out.put("coinTotal", bt == null ? snapshot.get("coinTotal") : bt.coinTotal());
        out.put("combosDone", bt == null ? snapshot.get("combosDone") : bt.combosDone());
        out.put("combosTotal", bt == null ? snapshot.get("combosTotal") : bt.combosTotal());
        out.put("refineDone", bt == null ? snapshot.get("refineDone") : bt.refineDone());
        out.put("refineTotal", bt == null ? snapshot.get("refineTotal") : bt.refineTotal());
        int percent = row.progressPercent();
        if (bt != null && ("DONE".equals(bt.status()) || "FAILED".equals(bt.status()) || "CANCELED".equals(bt.status()))) {
            // 回测已终态：整体进度按终态显示（中断的 FAILED 用已落库的局部进度，不伪装成 100%）。
            if (!"FAILED".equals(bt.status())) {
                percent = 100;
            } else {
                percent = legacyBacktestPercent(bt, row);
            }
        } else if (bt != null && percent <= 0) {
            percent = progressPercent(bt, 0, 1);
        }
        out.put("percent", Math.max(0, Math.min(100, percent)));
        out.put("elapsedMs", snapshot.get("elapsedMs") != null ? snapshot.get("elapsedMs") : durationMs(row));
        Object eta = snapshot.get("etaSeconds");
        out.put("etaSeconds", eta);
        boolean running = "RUNNING".equals(row.status());
        out.put("stale", running && row.updatedAt() != null
                && java.time.Duration.between(row.updatedAt().toInstant(), java.time.Instant.now()).toSeconds() > 180);
        out.put("updatedAt", row.updatedAt() == null ? null : row.updatedAt().toString());
        return out;
    }

    /** 旧记录没有 refine 进度时：中断在粗筛，用 combos 比例折算到 70% 粗筛段；否则按完成为 100%。 */
    private static int legacyBacktestPercent(BacktestRunRow bt, AutopilotRunRow row) {
        String err = row.error() == null ? "" : row.error();
        if (!(err.contains("进程重启") || err.contains("中断") || err.toLowerCase(java.util.Locale.ROOT).contains("interrupted"))) {
            return 100;
        }
        int total = Math.max(1, bt.combosTotal());
        int done = Math.max(0, Math.min(total, bt.combosDone()));
        return (int) Math.round((double) done / total * 70d);
    }

    /** 每次写入进度都对 detail 快照取 SHA-256；awaitBacktest 只在这份内容变化时落库，避免 5 秒一轮刷写。 */
    private String sha256(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest((text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return String.valueOf(text == null ? 0 : text.hashCode());
        }
    }

    private Map<String, Object> parseDetail(String text) {
        if (text == null || text.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> map = objectMapper.readValue(text, Map.class);
            return map == null ? new LinkedHashMap<>() : map;
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * 批次明细：detail.batches 里已有配置/判定；再按 backtestRunId 补上回测的实时状态与离线可还原的判定，
     * 旧记录 detail 为空时也能从关联回测拼出至少一条批次明细。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> batchesOf(AutopilotRunRow row, Map<String, Object> detail) {
        List<Map<String, Object>> source = new ArrayList<>();
        Object raw = detail.get("batches");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    source.add(new LinkedHashMap<>((Map<String, Object>) map));
                }
            }
        }
        if (source.isEmpty() && row.backtestRunId() != null) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("backtestRunId", row.backtestRunId());
            source.add(one);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> batch : source) {
            Long btId = batch.get("backtestRunId") instanceof Number n ? n.longValue() : null;
            if (btId != null) {
                BacktestRunRow bt = backtestRepository.findRun(btId);
                if (bt != null) {
                    batch.put("backtestStatus", bt.status());
                    batch.put("phase", bt.phase());
                    batch.put("coinDone", bt.coinDone());
                    batch.put("coinTotal", bt.coinTotal());
                    batch.put("combosDone", bt.combosDone());
                    batch.put("combosTotal", bt.combosTotal());
                    batch.put("refineDone", bt.refineDone());
                    batch.put("refineTotal", bt.refineTotal());
                    batch.put("backtestStartedAt", bt.startedAt() == null ? null : bt.startedAt().toString());
                    batch.put("backtestFinishedAt", bt.finishedAt() == null ? null : bt.finishedAt().toString());
                    if (bt.error() != null) {
                        batch.put("backtestError", bt.error());
                    }
                }
                if (batch.get("verdicts") == null) {
                    batch.put("verdicts", backtestRepository.countByVerdict(btId));
                }
                if (batch.get("candidateResultId") == null) {
                    batch.put("candidateResultId", backtestRepository.findTopCandidateId(btId));
                }
            }
            out.add(batch);
        }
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
