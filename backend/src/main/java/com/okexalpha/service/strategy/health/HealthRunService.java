package com.okexalpha.service.strategy.health;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.FundingRateRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.KlineRow;
import com.okexalpha.domain.KlineType;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.FundingRateRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.live.RealAccountSource;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.service.sync.PositionTierService;
import com.okexalpha.strategy.engine.ShadowMath;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.strategy.health.BotContext;
import com.okexalpha.strategy.health.CoinContext;
import com.okexalpha.strategy.health.CoinHealthRules;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.DataQuality;
import com.okexalpha.strategy.health.DcaRules;
import com.okexalpha.strategy.health.HealthArbiter;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthPlanMath;
import com.okexalpha.strategy.health.HealthRules;
import com.okexalpha.strategy.health.PortfolioRules;
import com.okexalpha.strategy.health.RuleResult;
import com.okexalpha.strategy.health.StressEngine;
import com.okexalpha.strategy.health.SystemRules;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 健康度体检的总编排（三轴状态模型的生产入口）。
 *
 * <p>本类只做四件事：<b>采集上下文 → 跑规则 → 过仲裁器 → 落三张表</b>。所有判断逻辑都在纯函数里
 * （{@link CoinHealthRules} / {@link DcaRules} / {@link PortfolioRules} / {@link SystemRules} /
 * {@link HealthArbiter}），本类不写任何阈值、不做任何降级——规则的正确性因此可以在单测里用固定输入
 * 钉死，而不用起 Spring、不用连数据库。</p>
 *
 * <p>采集失败的语义必须区分清楚：<b>拿不到数据</b>要产出 UNKNOWN（可信度 UNAVAILABLE），
 * <b>算出来是安全的</b>要产出 OK。二者混同是健康度系统最典型的误杀来源——一次网络抖动让所有币变成
 * UNKNOWN 尚可接受，但变成 CRITICAL 就会把仓位平在最低点。因此本类里所有上游调用都单独 try/catch，
 * 失败时降级成「该维度缺失」而不是「该维度告警」。</p>
 */
@Service
public class HealthRunService {

    private static final Logger log = LoggerFactory.getLogger(HealthRunService.class);

    /** 单轮最多拉多少台机器人的子订单（每台一次上游调用，防止体检把限速吃光）。 */
    private static final int MAX_SUB_ORDER_BOTS = 10;

    /** 单轮最多拉多少台机器人的实时持仓（同上，独立预算：子订单与持仓各拉一次）。 */
    private static final int MAX_BOT_POSITION_BOTS = 10;

    /** 参数漂移比对的相对容差：交易所侧字符串精度有限，浮点直比会全员误报。 */
    private static final double DRIFT_TOLERANCE = 1e-6;

    /** DCA 机器人「状态卡住」的阈值。 */
    private static final long STATE_STUCK_MS = 30L * 60_000L;

    /** starting 状态的宽限期（比其它状态短：卡在启动通常意味着上游拒单）。 */
    private static final long STARTING_STUCK_MS = 10L * 60_000L;

    /** 1 分钟 K 线的周期；也是「单币最快多久能更新一次」的物理下限。 */
    private static final long ONE_MINUTE_MS = 60_000L;

    /** 持仓来源：影子账本里的一笔仓。 */
    public static final String SOURCE_SHADOW = "SHADOW";

    /** 持仓来源：交易所账户里的真实仓（手动下单或机器人下单）。 */
    public static final String SOURCE_REAL = "REAL";

    /**
     * 该币 1m K 线在<strong>健康运行</strong>时最老能有多旧（毫秒）。
     *
     * <p>这不是「K 线周期」而是「数据管道的节奏」：数据只由定时增量同步写入，所以最新一根的年龄
     * 由 同步间隔 + 同步滞后 + 一根 K 线周期 决定。写死 60 秒（周期）会让判据比管道快 6 倍——
     * 实测每轮同步之间必然有 2/3 的时间被判陈旧，规则变成随机闪烁的噪音，这个判据就失效了。</p>
     */
    private final long expectedKlineIntervalMs;

    /** 1m K 线滞后超过这个量，可信度降为 DELAYED（只降级、不升级）：正常节奏之上又整整错过一轮同步。 */
    private final long klineDelayedMs;

    private final ShadowRepository shadowRepository;
    private final ShadowEngine shadowEngine;
    private final MartingaleBotService martingaleBotService;
    private final DcaBotService dcaBotService;
    private final CoinProfileService coinProfileService;
    private final HealthStateRepository stateRepository;
    private final HealthVerdictRepository verdictRepository;
    private final PositionTierService positionTierService;
    private final KlineRepository klineRepository;
    private final FundingRateRepository fundingRateRepository;
    private final OkxApiClient okxApiClient;
    private final OkxTradeClient tradeClient;
    private final RealAccountSource realAccountSource;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;

    /** 上一轮体检的开始时刻（SYSTEM.SHADOW_SCHEDULER 用它判「体检自身是否停摆」）。 */
    private final AtomicLong lastRunAtMs = new AtomicLong(0L);

    /** 单测入口：按默认同步节奏（5 分钟一轮 + 60 秒滞后）折算行情新鲜度判据。 */
    public HealthRunService(ShadowRepository shadowRepository, ShadowEngine shadowEngine,
            MartingaleBotService martingaleBotService, DcaBotService dcaBotService,
            CoinProfileService coinProfileService, HealthStateRepository stateRepository,
            HealthVerdictRepository verdictRepository, PositionTierService positionTierService,
            KlineRepository klineRepository, FundingRateRepository fundingRateRepository,
            OkxApiClient okxApiClient, OkxTradeClient tradeClient, RealAccountSource realAccountSource,
            OkxProperties properties, ObjectMapper objectMapper) {
        this(shadowRepository, shadowEngine, martingaleBotService, dcaBotService, coinProfileService,
                stateRepository, verdictRepository, positionTierService, klineRepository,
                fundingRateRepository, okxApiClient, tradeClient, realAccountSource, properties, objectMapper,
                300_000L, 60_000L);
    }

    /**
     * 生产入口：要多两个同步节奏参数，用于把「行情新鲜」判据对齐真实数据管道。
     *
     * @param incrementalIntervalMs 增量同步间隔（{@code okx.sync.incremental.interval-ms}）
     * @param incrementalLagMs      增量同步的写入滞后（{@code okx.sync.incremental.lag-ms}）
     */
    @Autowired
    public HealthRunService(ShadowRepository shadowRepository, ShadowEngine shadowEngine,
            MartingaleBotService martingaleBotService, DcaBotService dcaBotService,
            CoinProfileService coinProfileService, HealthStateRepository stateRepository,
            HealthVerdictRepository verdictRepository, PositionTierService positionTierService,
            KlineRepository klineRepository, FundingRateRepository fundingRateRepository,
            OkxApiClient okxApiClient, OkxTradeClient tradeClient, RealAccountSource realAccountSource,
            OkxProperties properties, ObjectMapper objectMapper,
            @Value("${okx.sync.incremental.interval-ms:300000}") long incrementalIntervalMs,
            @Value("${okx.sync.incremental.lag-ms:60000}") long incrementalLagMs) {
        this.shadowRepository = shadowRepository;
        this.shadowEngine = shadowEngine;
        this.martingaleBotService = martingaleBotService;
        this.dcaBotService = dcaBotService;
        this.coinProfileService = coinProfileService;
        this.stateRepository = stateRepository;
        this.verdictRepository = verdictRepository;
        this.positionTierService = positionTierService;
        this.klineRepository = klineRepository;
        this.fundingRateRepository = fundingRateRepository;
        this.okxApiClient = okxApiClient;
        this.tradeClient = tradeClient;
        this.realAccountSource = realAccountSource;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.expectedKlineIntervalMs = expectedKlineIntervalMs(incrementalIntervalMs, incrementalLagMs);
        this.klineDelayedMs = this.expectedKlineIntervalMs + this.expectedKlineIntervalMs / 2L;
    }

    /**
     * 该币 1m K 线在健康状态下的最大年龄：同步间隔 + 写入滞后 + 一根 K 线周期。
     *
     * <p>三个来源都可能给不出合法值（配置写错、开关关掉），任一非法就退回默认节奏，
     * 绝不让一个坏配置把判据变成「永远新鲜」或「永远陈旧」——那两种失败都会让风险看不见。</p>
     */
    static long expectedKlineIntervalMs(long incrementalIntervalMs, long incrementalLagMs) {
        long interval = incrementalIntervalMs > 0L ? incrementalIntervalMs : 300_000L;
        long lag = incrementalLagMs >= 0L ? incrementalLagMs : 60_000L;
        return Math.max(ONE_MINUTE_MS, interval + lag + ONE_MINUTE_MS);
    }

    /** 一轮体检的结果统计。 */
    public record RunResult(int coins, int bots, int rules, int critical, int warn, int warnEffective,
            int watch, int unknown, boolean blocking, long durationMs, String summary) {
    }

    // ------------------------------------------------------------------ 主流程

    /**
     * 跑一轮体检。
     *
     * <p>对象清单来自两处：影子账本的未平仓持仓（按币）、本地账本里仍活着的马丁机器人（按机器人）。
     * 组合层与系统层每轮各出一次。任一段抛异常只影响该段，其它段照常落库——体检不该是原子的，
     * 但也不该因为一个币的脏数据让全账户失明。</p>
     */
    public RunResult run() {
        long startedAtMs = Instant.now().toEpochMilli();
        return run(null);
    }

    /** 当前交易所真实持有的合约 instId 集合，供 /health/coins?scope=active 过滤。 */
    public Set<String> activeCoinIds() {
        Set<String> out = new LinkedHashSet<>();
        for (ExPos real : exchangePositions()) {
            if (real.instId() != null && !real.instId().isBlank()) {
                out.add(real.instId());
            }
        }
        return out;
    }

    /**
     * 跑一轮体检，并复用调用方给出的批次时刻。
     *
     * <p>批次时刻必须是<strong>同一个值</strong>：旧九条规则（{@code HealthCheckEngine}）、V3 规则、
     * 以及门禁读的 {@code latestBlockingCriticalCount()} 都靠 {@code checked_at = max(checked_at)} 对齐。
     * 如果各自取一次 {@code now()}，两个批次只差几毫秒，门禁就会只看见其中一批——V3 的阻断结论可能被
     * 旧规则的批次挤掉，等于门禁形同虚设。所以由最外层（一轮体检）决定时刻，剩下的全部引用它。</p>
     *
     * @param batchOverride 本轮批次时刻；传 null 表示自己取当前时刻（手动触发 {@code POST /health/run} 走这条路）
     */
    public RunResult run(OffsetDateTime batchOverride) {
        long startedAtMs = Instant.now().toEpochMilli();
        OffsetDateTime batch = batchOverride != null
                ? batchOverride
                : OffsetDateTime.ofInstant(Instant.ofEpochMilli(startedAtMs), ZoneOffset.UTC);
        Tally tally = new Tally();
        int coins = 0;
        int bots = 0;
        Map<String, Long> klineLagMs = new LinkedHashMap<>();
        try {
            RealAccountSource.Funds realFunds = realFundsOrNull();
            boolean realBasis = realFunds != null && realFunds.available() && realFunds.equityUsd() > 0d;
            Map<String, Double> prices = prices();
            // 账本口径只能二选一：真实账户可用时，本轮体检只覆盖真实在场持仓/真实机器人；
            // 真实账户不可用时才回退影子账本。两者混在一起会让影子模拟仓的风险命中真实币。
            List<ShadowPositionRow> positions = realBasis ? List.of() : shadowRepository.openPositions();
            List<DcaBotRow> liveBots = dcaBotService.liveBots();
            // 真实账户的在场持仓是本轮体检的一等对象，不是机器人的附属数据：
            // 过去只体检影子账本，导致 46 笔真实永续仓在页面上完全没有健康结论（表现为「无事发生」）。
            // 这里只采集一次，同时用于「币种画像预热」与 projects 内的按币/组合判断。
            List<ExPos> exchangePositions = exchangePositions();
            Map<String, Long> markTimes = markTimes();
            ProtectionScan protection = protectionScan();
            Set<String> instIds = new LinkedHashSet<>();
            for (ShadowPositionRow pos : positions) {
                if (pos.instId() != null && !pos.instId().isBlank()) {
                    instIds.add(pos.instId());
                }
            }
            if (realBasis) {
                for (ExPos real : exchangePositions) {
                    if (real.instId() != null && !real.instId().isBlank()) {
                        instIds.add(real.instId());
                    }
                }
            }
            for (DcaBotRow bot : liveBots) {
                if (bot.instId() != null && !bot.instId().isBlank()) {
                    instIds.add(bot.instId());
                }
            }
            Map<String, CoinProfile> profiles = instIds.isEmpty()
                    ? Map.of()
                    : coinProfileService.latestAll(List.copyOf(instIds));

            projects(positions, exchangePositions, liveBots, profiles, prices, markTimes, protection, klineLagMs,
                    batch, startedAtMs, tally, realFunds, realBasis);
            coins = instIds.size();
            bots = liveBots.size();
        } catch (RuntimeException ex) {
            // 整体失败不能伪装成「全绿」，也不能清空上一轮状态：只记一条 UNKNOWN 让门禁看得见。
            log.warn("健康度体检本轮失败，保留上一轮状态：{}", ex.toString());
            tally.unknown++;
        } finally {
            lastRunAtMs.set(startedAtMs);
        }
        long durationMs = Instant.now().toEpochMilli() - startedAtMs;
        String summary = "体检完成：持仓 " + coins + " 笔、机器人 " + bots + " 台、判定 " + tally.total()
                + " 条（生效 CRITICAL " + tally.effectiveCritical + " / WARN " + tally.warn
                + " / WATCH " + tally.watch + " / UNKNOWN " + tally.unknown + "）"
                + (tally.blocking ? "，已置阻断位" : "");
        return new RunResult(coins, bots, tally.total(), tally.critical, tally.warn, tally.effectiveCritical,
                tally.watch, tally.unknown, tally.blocking, durationMs, summary);
    }

    private void projects(List<ShadowPositionRow> positions, List<ExPos> exchangePositions, List<DcaBotRow> liveBots,
            Map<String, CoinProfile> profiles, Map<String, Double> prices, Map<String, Long> markTimes,
            ProtectionScan protection, Map<String, Long> klineLagMs, OffsetDateTime batch, long nowMs, Tally tally,
            RealAccountSource.Funds realFunds, boolean realBasis) {
        Map<String, List<RuleResult>> byCoin = new LinkedHashMap<>();
        Map<Long, StrategyParams> paramsById = shadowEngine.strategyParams();

        // 同一个 instId 上可能同时挂着影子账本的仓、真实账户的仓（手动仓 + 机器人仓），甚至多空两边。
        // 而 COIN 对象的 id 就是 instId——所以必须先按币归拢，再对每条规则取「最严重的那一条」。
        // 早先用 map.put 覆盖，等于让最后读到的那笔仓代表整个币：空头快爆了、多头很安全时，
        // 整币会因为遍历顺序而随机显示成 OK。真实账户的 46 笔永续仓过去完全不在对象集里，
        // 页面上的「无事发生」是漏检而不是安全。
        Map<String, List<HeldPosition>> byInst = new LinkedHashMap<>();
        if (realBasis) {
            for (ExPos real : exchangePositions) {
                if (real.instId() == null || real.instId().isBlank()) {
                    continue;
                }
                byInst.computeIfAbsent(real.instId(), k -> new ArrayList<>())
                        .add(heldOfExchange(real, markTimes, protection));
            }
        } else {
            for (ShadowPositionRow pos : positions) {
                if (pos.instId() == null || pos.instId().isBlank()) {
                    continue;
                }
                byInst.computeIfAbsent(pos.instId(), k -> new ArrayList<>())
                        .add(heldOfShadow(pos, paramsById, prices));
            }
        }
        for (Map.Entry<String, List<HeldPosition>> entry : byInst.entrySet()) {
            String instId = entry.getKey();
            List<HeldPosition> held = entry.getValue();
            try {
                Map<String, RuleResult> worst = new LinkedHashMap<>();
                for (HeldPosition one : held) {
                    for (RuleResult raw : coinRules(one, profiles.get(instId), klineLagMs, nowMs)) {
                        RuleResult prev = worst.get(raw.ruleId());
                        if (prev == null
                                || HealthLevel.severity(raw.level()) > HealthLevel.severity(prev.level())) {
                            worst.put(raw.ruleId(), raw);
                        }
                    }
                }
                List<RuleResult> merged = new ArrayList<>(worst.size());
                for (RuleResult one : worst.values()) {
                    merged.add(held.size() > 1 ? one.withMetric("coinPositions", held.size()) : one);
                }
                byCoin.put(instId, merged);
            } catch (RuntimeException ex) {
                byCoin.put(instId, List.of(RuleResult.unknown(HealthRules.POS_LIQ_PROXIMITY,
                        HealthObjectKind.COIN, instId,
                        "该币的健康度采集异常，本轮跳过：" + ex.getMessage(), Map.of())));
            }
        }
        // M3 覆盖自检：应该产出结论的对象 = 持仓币 + 在册机器人；实际产出的在这里累加。
        // 采集异常被整轮跳过的对象只能靠这个差额被发现——它在页面上否则表现为「无事发生」。
        int expectedObjects = byCoin.size() + liveBots.size();
        int checkedObjects = 0;
        for (List<RuleResult> raw : byCoin.values()) {
            persist(raw, batch, nowMs, tally);
            if (raw != null && !raw.isEmpty()) {
                checkedObjects++;
            }
        }

        List<BotFacts> botFacts = new ArrayList<>();
        Map<String, JsonNode> ongoingById = indexByAlgoId(ongoingQuietly());
        int subOrderBudget = MAX_SUB_ORDER_BOTS;
        int botPositionBudget = MAX_BOT_POSITION_BOTS;
        for (DcaBotRow bot : liveBots) {
            List<Double> fills = subOrderBudget > 0 ? subOrderFills(bot.algoId()) : List.of();
            if (subOrderBudget > 0 && !fills.isEmpty()) {
                subOrderBudget--;
            }
            // 账户持仓接口有延迟且不保证覆盖机器人仓位，所以机器人仓位优先以它自己那条线为准；
            // 拿不到再退回账户持仓。单轮设预算是因为每台一次上游调用，不能把限速吃光。
            List<ExPos> botPositions = List.of();
            if (botPositionBudget > 0) {
                botPositions = botPositions(bot, ongoingById.get(bot.algoId()));
                if (!botPositions.isEmpty()) {
                    botPositionBudget--;
                }
            }
            BotFacts facts;
            try {
                facts = botFacts(bot, ongoingById.get(bot.algoId()), profiles.get(bot.instId()), fills,
                        exchangePositions, botPositions, prices, nowMs);
            } catch (RuntimeException ex) {
                log.warn("机器人 {} 采集异常，本轮跳过：{}", bot.algoId(), ex.toString());
                continue;
            }
            botFacts.add(facts);
            persist(DcaRules.evaluate(facts.context()), batch, nowMs, tally);
            checkedObjects++;
        }

        try {
            persist(portfolioRules(positions, exchangePositions, botFacts, profiles, nowMs, realFunds, realBasis),
                    batch, nowMs, tally);
        } catch (RuntimeException ex) {
            log.warn("组合层健康度计算失败：{}", ex.toString());
        }
        // 系统层最后跑：OBJECT_COVERAGE 要等按币/按机器人的实际产出都统计完才有意义。
        try {
            persist(systemRules(klineLagMs, nowMs, expectedObjects, checkedObjects, realFunds, realBasis), batch,
                    nowMs, tally);
        } catch (RuntimeException ex) {
            log.warn("系统层健康度计算失败：{}", ex.toString());
        }
    }

    // ------------------------------------------------------------------ 按币

    /**
     * 持仓的归一化视图：影子账本的一笔仓与真实账户的一笔仓，除了来源不同，规则需要的东西完全一样。
     *
     * <p>做成一个中间结构而不是给规则加两套入口，是因为「同一币的两种仓必须用同一套阈值」——
     * 真实手动仓与影子仓如果在页面上一套宽、一套松，人就会拿两套数字互相说服。</p>
     *
     * @param stopPx        0 表示没有止损；真实手动仓永远是 0
     * @param maxHoldHours  0 表示没有计划持有时间（手动仓不设超时）
     * @param source        {@link #SOURCE_SHADOW} 或 {@link #SOURCE_REAL}
     */
    private record HeldPosition(String instId, boolean longSide, double entryPx, double markPx, double liqPx,
            double leverage, double notionalUsd, double marginUsd, double unrealizedPnlPct, long openedAtMs,
            double stopPx, double maxHoldHours, String source, long markTsMs, boolean protectionKnown) {
    }

    /** 影子账本的一笔仓 → 归一化视图。止损价从策略参数现算（账本上没有这一列）。 */
    private static HeldPosition heldOfShadow(ShadowPositionRow pos, Map<Long, StrategyParams> paramsById,
            Map<String, Double> prices) {
        boolean longSide = !StrategyParams.SHORT.equalsIgnoreCase(pos.side());
        double markPx = markOf(pos, prices);
        double leverage = positive(pos.leverage() == null ? 0d : pos.leverage(), 1d);
        double entryPx = positive(pos.entryPx() == null ? 0d : pos.entryPx(), markPx);
        double notionalUsd = positive(pos.notionalUsd() == null ? 0d : pos.notionalUsd(), 0d);
        double marginUsd = positive(pos.marginUsd() == null ? 0d : pos.marginUsd(),
                leverage > 0d ? notionalUsd / leverage : 0d);
        StrategyParams params = pos.strategyId() == null ? null : paramsById.get(pos.strategyId());
        double stopPx = 0d;
        if (params != null && params.stopLossPct() > 0d && entryPx > 0d && marginUsd > 0d && notionalUsd > 0d) {
            double qty = notionalUsd / entryPx;
            if (qty > 0d) {
                stopPx = ShadowMath.stopPrice(entryPx, longSide, params.stopLossPct(), marginUsd, qty);
            }
        }
        long openedAtMs = pos.openedAt() == null ? 0L : pos.openedAt().toInstant().toEpochMilli();
        double uPnl = pos.unrealizedPnl() == null ? 0d : pos.unrealizedPnl();
        double pnlPct = marginUsd > 0d
                ? uPnl / marginUsd * 100d
                : (longSide ? (markPx - entryPx) / entryPx : (entryPx - markPx) / entryPx) * 100d * leverage;
        return new HeldPosition(pos.instId(), longSide, entryPx, markPx,
                positive(pos.liqPx() == null ? 0d : pos.liqPx(), 0d), leverage, notionalUsd, marginUsd, pnlPct,
                openedAtMs, stopPx, params == null ? 0d : params.maxHoldHours(), SOURCE_SHADOW, 0L, true);
    }

    /**
     * 交易所的一笔真实持仓 → 归一化视图。
     *
     * <p>账户持仓接口不给保证金与浮亏，所以两者都由名义额与价格反算：保证金 = 名义 / 杠杆，
     * 浮亏率 = 价格变动 × 杠杆。这两个量正好是规则要的口径（强平距离与浮亏相对波动），
     * 拿合约张数去凑反而会引入 ctVal 误差。</p>
     */
    private static HeldPosition heldOfExchange(ExPos real, Map<String, Long> markTimes, ProtectionScan protection) {
        double leverage = positive(real.leverage(), 1d);
        double entryPx = positive(real.avgPx(), real.markPx());
        double notionalUsd = positive(real.notionalUsd(), 0d);
        double marginUsd = leverage > 0d ? notionalUsd / leverage : 0d;
        double pnlPct = entryPx > 0d
                ? (real.longSide() ? (real.markPx() - entryPx) / entryPx : (entryPx - real.markPx()) / entryPx)
                        * 100d * leverage
                : 0d;
        String key = real.instId() + "|" + (real.longSide() ? "long" : "short");
        Stop stop = protection.stops().get(key);
        if (stop == null) {
            stop = protection.stops().get(real.instId());
        }
        double stopPx = stop == null ? 0d : positive(stop.price(), 0d);
        boolean protectionKnown = stopPx > 0d || protection.verified();
        long markTsMs = markTimes.getOrDefault(real.instId(), 0L);
        return new HeldPosition(real.instId(), real.longSide(), entryPx, real.markPx(), positive(real.liqPx(), 0d),
                leverage, notionalUsd, marginUsd, pnlPct, real.openedAtMs(), stopPx, 0d, SOURCE_REAL,
                markTsMs, protectionKnown);
    }

    private List<RuleResult> coinRules(HeldPosition held, CoinProfile profile, Map<String, Long> klineLagMs,
            long nowMs) {
        String instId = held.instId();
        boolean longSide = held.longSide();
        double markPx = held.markPx();
        if (!(markPx > 0d)) {
            // 价格拿不到：只产出 UNKNOWN。绝不能按 0 价去算距离——那会同时算出「100% 安全」与「已爆仓」。
            return List.of(RuleResult.unknown(HealthRules.POS_PRICE_STALE, HealthObjectKind.COIN, instId,
                    "拿不到该币标记价，本轮无法判断强平/止损距离", RuleResult.map("markPx", markPx,
                            "positionSource", held.source())));
        }
        double leverage = positive(held.leverage(), 1d);
        double entryPx = positive(held.entryPx(), markPx);
        double notionalUsd = positive(held.notionalUsd(), 0d);
        double marginUsd = positive(held.marginUsd(), leverage > 0d ? notionalUsd / leverage : 0d);
        double contracts = contracts(notionalUsd, markPx, profile);
        double mmr = mmrOf(instId, contracts);
        double liqPx = positive(held.liqPx(), ShadowMath.liqPrice(entryPx, longSide, leverage));

        long lastKlineTsMs = lastKlineTs(instId);
        klineLagMs.merge(instId,
                lastKlineTsMs <= 0L ? Long.MAX_VALUE : Math.max(0L, nowMs - lastKlineTsMs), Math::max);
        FundingHistory funding = fundingHistory(instId, longSide, held.openedAtMs(), nowMs);
        CoinContext ctx = new CoinContext(instId, longSide, markPx, liqPx, held.stopPx() > 0d, held.stopPx(),
                leverage, notionalUsd, marginUsd, held.unrealizedPnlPct(), held.openedAtMs(), held.maxHoldHours(),
                mmr, profile,
                profile == null ? Double.NaN : safe(profile.er4h()),
                profile == null ? Double.NaN : safe(profile.er30m()),
                shadowRepository.latestFundingRate(instId), nextFundingTimeMs(instId), lastKlineTsMs,
                expectedKlineIntervalMs,
                coinProfileService.currentSpreadBps(instId), coinQuality(profile, lastKlineTsMs, nowMs), nowMs,
                held.markTsMs(), held.protectionKnown(), funding.cumulativeHeadwind(), funding.known());
        return CoinHealthRules.evaluate(ctx);
    }

    /** 持仓期内已结算资金费累计；只统计开仓之后、当前时刻之前且已结算的记录。 */
    private record FundingHistory(Double cumulativeHeadwind, boolean known) {
    }

    private FundingHistory fundingHistory(String instId, boolean longSide, long openedAtMs, long nowMs) {
        if (openedAtMs <= 0L || nowMs <= openedAtMs) {
            return new FundingHistory(null, false);
        }
        try {
            List<FundingRateRow> rows = fundingRateRepository.query(instId, openedAtMs, nowMs, 500, false);
            double cumulative = 0d;
            for (FundingRateRow row : rows) {
                if (row == null || !row.settled() || row.fundingRate() == null
                        || row.fundingTimeMs() <= openedAtMs || row.fundingTimeMs() > nowMs) {
                    continue;
                }
                cumulative += longSide ? row.fundingRate() : -row.fundingRate();
            }
            return new FundingHistory(cumulative, true);
        } catch (RuntimeException ex) {
            log.debug("读取 {} 持仓期资金费历史失败，累计值不可用：{}", instId, ex.toString());
            return new FundingHistory(null, false);
        }
    }

    // ------------------------------------------------------------------ 按机器人

    /** 采集一台机器人所需的全部事实，连同组装好的 {@link BotContext}。 */
    private record BotFacts(BotContext context, double investmentUsd) {
    }

    private BotFacts botFacts(DcaBotRow bot, JsonNode ongoing, CoinProfile profile, List<Double> fills,
            List<ExPos> exchangePositions, List<ExPos> botPositions, Map<String, Double> prices, long nowMs) {
        String instId = bot.instId();
        List<ExPos> positions = positionsOf(instId, botPositions, exchangePositions);
        List<BotContext.Position> current = new ArrayList<>();
        double contracts = 0d;
        double anchorPx = 0d;
        double anchorNotional = 0d;
        for (ExPos p : positions) {
            current.add(new BotContext.Position(p.instId(), p.longSide(), p.avgPx(), p.markPx(), p.liqPx(),
                    p.contracts(), p.notionalUsd(), p.leverage()));
            contracts += p.contracts();
            if (p.avgPx() > 0d && p.notionalUsd() > 0d) {
                anchorPx += p.avgPx() * p.notionalUsd();
                anchorNotional += p.notionalUsd();
            }
        }
        if (anchorNotional > 0d) {
            anchorPx = anchorPx / anchorNotional;
        }
        if (!(anchorPx > 0d)) {
            // 没仓位只有两种情况：还没成交，或者已经止盈走完。都用层位锚点价代替——只影响「距离类」展示。
            anchorPx = prices.getOrDefault(instId, 0d);
        }
        if (!(anchorPx > 0d)) {
            // 影子价只覆盖持仓币：机器人挂在一个既无交易所持仓、也无影子仓位的币上时（O 就是这样），
            // 锚点为 0 会让 planFromSnapshot 直接返回 null，于是这台机器人的生存推演、层位适配、
            // 预算校验一起退成 UNKNOWN——本来能算的规则集体失明。退回最新 1m 收盘价即可。
            anchorPx = lastClose(instId);
        }
        JsonNode params = paramsNode(bot);
        if (positions.isEmpty()) {
            // 没有持仓时锚点是现价，而 tpPrice 是上一轮按建仓均价算出来的绝对价：
            // 拿现价折算会把 0.3% 的止盈读成 18%，DCA_TP_FIT 于是永远说「覆盖成本」——静默失明。
            params = withoutTpPrice(params);
        }
        StressEngine.Plan plan = HealthPlanMath.planFromSnapshot(instId, params, anchorPx);
        double mmr = plan == null ? StressEngine.DEFAULT_MMR : mmrOf(instId, contracts);
        double investment = investmentOf(bot, plan);
        double equity = equityUsd();
        double cap = profile == null ? PortfolioRules.exposureCap(CoinProfile.TIER_C)
                : profile.coinExposureLimit();

        boolean vanished = ongoing == null;
        boolean stateStuck = stateStuck(bot, nowMs);
        String drift = paramDrift(bot, ongoing, positions);
        String quality = coinQuality(profile, lastKlineTs(instId), nowMs);

        BotContext ctx = new BotContext(bot, plan, profile, current, fills, investment, equity, cap,
                stateStuck, vanished, drift != null, drift == null ? "" : drift, feeTaker(), mmr, quality,
                profile == null ? Double.NaN : safe(profile.er4h()), nowMs);
        return new BotFacts(ctx, investment);
    }

    /**
     * 该机器人当前的持仓：机器人自己的持仓明细优先，账户持仓接口只作兜底。
     *
     * <p>两条来源的口径不一样：账户持仓（{@code /account/positions}）是用户手动仓与机器人仓的混合视图，
     * 且不保证实时把机器人仓位列出来——实测多台机器人在它里面完全看不到，于是「有仓位」被判成
     * 「无仓位」，依赖均价的止盈适配规则集体退化成「不适用」。机器人自己的明细里带 avgPx / liqPx /
     * notionalUsd，正是层位与生存推演要用的口径，所以它以第一条优先。</p>
     */
    private static List<ExPos> positionsOf(String instId, List<ExPos> botPositions, List<ExPos> exchangePositions) {
        List<ExPos> out = new ArrayList<>();
        for (ExPos p : botPositions) {
            if (instId != null && instId.equals(p.instId())) {
                out.add(p);
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        for (ExPos p : exchangePositions) {
            if (instId != null && instId.equals(p.instId())) {
                out.add(p);
            }
        }
        return out;
    }

    /** 全成交所需的保证金总额：有本地快照就用层位重算，否则退回机器人登记的名义额。 */
    private static double investmentOf(DcaBotRow bot, StressEngine.Plan plan) {
        if (plan != null) {
            double sum = 0d;
            for (StressEngine.LayerFill layer : StressEngine.layers(plan)) {
                sum += layer.marginUsd();
            }
            if (sum > 0d) {
                return sum;
            }
        }
        if (bot.investmentUsd() != null && bot.investmentUsd() > 0d) {
            return bot.investmentUsd();
        }
        return 0d;
    }

    /** 机器人是否卡在某个过渡状态上。starting 的宽限期更短：卡住通常意味着上游一直拒单。 */
    private static boolean stateStuck(DcaBotRow bot, long nowMs) {
        String state = bot.state();
        if (state == null || state.isBlank()) {
            return false;
        }
        boolean transitional = DcaBotRow.STATE_STOPPING.equals(state)
                || DcaBotRow.STATE_PENDING_SIGNAL.equals(state)
                || DcaBotRow.STATE_NO_CLOSE_POSITION.equals(state)
                || DcaBotRow.STATE_STARTING.equals(state);
        if (!transitional) {
            return false;
        }
        long since = bot.stateSince() != null ? bot.stateSince().toInstant().toEpochMilli()
                : (bot.lastSeenAt() != null ? bot.lastSeenAt().toInstant().toEpochMilli() : nowMs);
        long limit = DcaBotRow.STATE_STARTING.equals(state) ? STARTING_STUCK_MS : STATE_STUCK_MS;
        return nowMs - since > limit;
    }

    /**
     * 参数漂移：把建仓快照与「交易所现在看到的现实」逐项比。
     *
     * <p>只比能观测到的量——方向、杠杆、合约。官方 ongoing 不回传完整参数，硬去比 pxSteps 这类字段
     * 只会得到一串「取不到所以不相等」的误报。比不出来的项一律算一致。</p>
     */
    private String paramDrift(DcaBotRow bot, JsonNode ongoing, List<ExPos> positions) {
        JsonNode params = paramsNode(bot);
        if (params == null || params.isNull() || params.isMissingNode()) {
            return null;
        }
        List<String> drift = new ArrayList<>();
        String snapshotSide = HealthPlanMath.text(params, "direction");
        String ongoingSide = ongoing == null ? "" : ongoing.path("direction").asString("").trim();
        if (!snapshotSide.isBlank() && !ongoingSide.isBlank()
                && !snapshotSide.equalsIgnoreCase(ongoingSide)) {
            drift.add("方向 " + snapshotSide + " → " + ongoingSide);
        }
        Double snapshotLever = HealthPlanMath.num(params, "leverage");
        if (snapshotLever != null) {
            for (ExPos p : positions) {
                if (p.leverage() > 0d && Math.abs(p.leverage() - snapshotLever) > DRIFT_TOLERANCE) {
                    drift.add("杠杆 " + fmt(snapshotLever) + " → " + fmt(p.leverage()));
                    break;
                }
            }
        }
        return drift.isEmpty() ? null : String.join("；", drift);
    }

    // ------------------------------------------------------------------ 组合层

    /**
     * 组合层敞口。
     *
     * <p>敞口 = 影子账本名义 + <b>真实账户在场名义</b> + 机器人已成交名义。真实账户必须计入，
     * 否则页面会一边显示 46 笔真实永续仓浮亏、一边告诉你是「0% 单币敞口」。
     * 而真实账户持仓里本来就包含机器人开的那部分，所以先扣掉机器人已成交额，
     * 剩下的才算「手动仓」，再把机器人部分单独加回来——否则机器人仓位会被算两遍，
     * 那会让敞口上限在任何有机器人运行的币上直接爆掉。</p>
     */
    private List<RuleResult> portfolioRules(List<ShadowPositionRow> positions, List<ExPos> exchangePositions,
            List<BotFacts> botFacts, Map<String, CoinProfile> profiles, long nowMs,
            RealAccountSource.Funds realFunds, boolean realBasis) {
        Map<String, Double> perpetual = new LinkedHashMap<>();
        Map<String, Double> botsFilled = new LinkedHashMap<>();
        if (realBasis) {
            Map<String, Double> botFilled = new LinkedHashMap<>();
            for (BotFacts facts : botFacts) {
                String instId = facts.context().instId();
                if (instId == null) {
                    continue;
                }
                botFilled.merge(instId, facts.context().filledNotionalUsd(), Double::sum);
            }
            Map<String, Double> realNotional = new LinkedHashMap<>();
            for (ExPos real : exchangePositions) {
                if (real.instId() == null) {
                    continue;
                }
                realNotional.merge(real.instId(), positive(real.notionalUsd(), 0d), Double::sum);
            }
            botsFilled.putAll(botFilled);
            for (Map.Entry<String, Double> entry : realNotional.entrySet()) {
                double manual = entry.getValue() - botFilled.getOrDefault(entry.getKey(), 0d);
                if (manual > 0d) {
                    perpetual.merge(entry.getKey(), manual, Double::sum);
                }
            }
        } else {
            for (ShadowPositionRow pos : positions) {
                if (pos.instId() == null) {
                    continue;
                }
                double notional = positive(pos.notionalUsd() == null ? 0d : pos.notionalUsd(), 0d);
                perpetual.merge(pos.instId(), notional, Double::sum);
            }
        }

        Set<String> instIds = new LinkedHashSet<>();
        instIds.addAll(perpetual.keySet());
        instIds.addAll(botsFilled.keySet());
        List<PortfolioRules.CoinExposure> exposures = new ArrayList<>();
        Map<String, String> qualityByInst = new LinkedHashMap<>();
        for (String instId : instIds) {
            CoinProfile profile = profiles.get(instId);
            double perp = perpetual.getOrDefault(instId, 0d);
            double bots = botsFilled.getOrDefault(instId, 0d);
            String tier = profile == null || profile.liqTier() == null ? CoinProfile.TIER_C : profile.liqTier();
            exposures.add(new PortfolioRules.CoinExposure(instId, perp, bots, tier));
            qualityByInst.put(instId, profile == null ? DataQuality.PARTIAL : DataQuality.GOOD);
        }

        Map<String, Double> byCluster = new LinkedHashMap<>();
        Map<String, List<String>> membersOf = new LinkedHashMap<>();
        for (PortfolioRules.CoinExposure e : exposures) {
            String cluster = PortfolioRules.clusterOf(e.instId());
            byCluster.merge(cluster, e.totalNotionalUsd(), Double::sum);
            membersOf.computeIfAbsent(cluster, k -> new ArrayList<>()).add(e.instId());
        }
        List<PortfolioRules.ClusterExposure> clusters = new ArrayList<>();
        for (Map.Entry<String, Double> entry : byCluster.entrySet()) {
            clusters.add(new PortfolioRules.ClusterExposure(entry.getKey(),
                    List.copyOf(membersOf.getOrDefault(entry.getKey(), List.of())), entry.getValue()));
        }

        ShadowRepository.EquityStats stats = realBasis ? null : shadowRepository.portfolioEquityStats(nowMs);
        // 敞口与权益必须同一本账：实盘基准只用真实账户权益，影子基准只用影子快照。
        double equity = realBasis ? realFunds.equityUsd()
                : (stats == null ? 0d : stats.latestEquityUsd());
        List<RuleResult> out = new ArrayList<>(PortfolioRules.coinExposure(exposures, equity, qualityByInst));
        out.addAll(PortfolioRules.clusterExposure(clusters, equity));
        // 回撤必须同账本比较：实盘资金可用时记录实盘权益快照，用实盘自己的 30 天峰值；
        // 影子账本的峰值不能套在实盘权益上（否则 1000 U 的影子模拟峰值会把 800 U 的实盘账户判成 85% 回撤）。
        if (realBasis) {
            shadowRepository.recordAccountEquity(nowMs, realFunds.equityUsd(), realFunds.availableUsd(),
                    realFunds.positionCount());
            ShadowRepository.EquityStats realStats = shadowRepository.accountEquityStats(nowMs);
            double realPeak = realStats == null ? realFunds.equityUsd()
                    : Math.max(realStats.peakEquityUsd(), realFunds.equityUsd());
            out.add(PortfolioRules.accountDrawdown(realFunds.equityUsd(), realPeak, Double.NaN, "REAL"));
        } else {
            out.add(PortfolioRules.accountDrawdown(stats == null ? 0d : stats.latestEquityUsd(),
                    stats == null ? 0d : stats.peakEquityUsd(),
                    stats == null ? Double.NaN : stats.latestUnrealizedPnlUsd(), "SHADOW"));
        }
        return out;
    }

    // ------------------------------------------------------------------ 系统层

    private List<RuleResult> systemRules(Map<String, Long> klineLagMs, long nowMs, int expectedObjects,
            int checkedObjects, RealAccountSource.Funds realFunds, boolean realBasis) {
        double worstLagRatio = 0d;
        boolean anyLag = false;
        for (Long lag : klineLagMs.values()) {
            if (lag == null || lag == Long.MAX_VALUE) {
                continue;
            }
            anyLag = true;
            worstLagRatio = Math.max(worstLagRatio, (double) lag / (double) expectedKlineIntervalMs);
        }
        if (!anyLag) {
            // 没有任何币需要校验：不是「一切正常」，而是「本轮无对象」。用 -1 让规则层明确说「没有需要校验的币」。
            worstLagRatio = klineLagMs.isEmpty() ? -1d : Double.NaN;
        }
        long[] api = apiCounts();
        long last = lastRunAtMs.get();
        long schedulerLagMs = last <= 0L ? -1L : Math.max(0L, nowMs - last);
        long intervalMs = properties.strategy().health().intervalMs();
        double equity;
        double margin;
        if (realBasis) {
            // 真实账户口径：已用保证金 = 真实权益 - 真实可用余额；绝不能用影子账本占用去比真实权益。
            equity = realFunds.equityUsd();
            margin = Math.max(equity - realFunds.availableUsd(), 0d);
        } else {
            equity = equityUsd();
            margin = totalMarginUsd();
        }
        double utilization = equity > 0d ? margin / equity * 100d : -1d;
        SystemRules.SystemContext ctx = new SystemRules.SystemContext(worstLagRatio,
                api[0], api[1], api[2], api[3], runningBackfills(), schedulerLagMs, intervalMs, utilization,
                properties.strategy().health().minUtilizationPct(),
                properties.strategy().health().maxUtilizationPct(),
                DataQuality.GOOD, nowMs, expectedObjects, checkedObjects);
        return SystemRules.evaluate(ctx);
    }

    // ------------------------------------------------------------------ 落库

    /** 本轮计数，顺带记住有没有产生阻断位。 */
    private static final class Tally {
        int critical;
        int warn;
        int effectiveCritical;
        int watch;
        int unknown;
        boolean blocking;

        /** 本轮是否出现「可信 + 已确认 + 阻断规则」的生效 CRITICAL。门禁与前端只看这个。 */
        boolean hasBlocking() {
            return blocking;
        }

        int total() {
            return critical + warn + watch + unknown;
        }
    }

    /** 上一轮体检的开始时刻（毫秒）；0 表示本进程还没跑过。 */
    public long lastRunAtMs() {
        return lastRunAtMs.get();
    }

    /**
     * 体检的规则目录（前端与文档的单一来源）。
     *
     * <p>前端过去把 9 条规则名硬编码在 logic.ts 里，后端加一条规则前端就静默漏显示——规则目录必须由
     * 后端给，前端只负责渲染。</p>
     */
    public List<Map<String, Object>> ruleCatalog() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (com.okexalpha.strategy.health.HealthRule rule : HealthRules.all()) {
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

    /**
     * 把某个对象本轮的规则结果过仲裁器并落库。
     *
     * <p>落库路径有两处，<b>必须是同一个事务语义</b>：state 表是「这一轮结论是什么」，
     * verdict 表是「这一轮为什么这么判」。只写其中一张，下一轮就失去了确认计数（永远升不了级）
     * 或者失去了事后校准能力（阈值永远调不准）。</p>
     */
    private void persist(List<RuleResult> raw, OffsetDateTime batch, long nowMs, Tally tally) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        List<RuleResult> gated = HealthArbiter.applyDimensionGate(raw);
        for (RuleResult r : gated) {
            HealthStateRow prev = null;
            try {
                prev = stateRepository.find(r.objectKind(), r.objectId(), r.ruleId()).orElse(null);
            } catch (RuntimeException ex) {
                log.warn("读取健康度状态失败 {} {} {}：{}", r.objectKind(), r.objectId(), r.ruleId(), ex.toString());
            }
            HealthArbiter.Decision decision = HealthArbiter.decide(prev, r, nowMs);
            String level = decision.level();
            HealthStateRow state = decision.state();
            HealthStateRow row = new HealthStateRow(state.objectKind(), state.objectId(), state.rule(),
                    state.level(), state.prevLevel(), state.confirmationCount(), state.releaseCount(),
                    batch, state.pinnedUntil(), state.pinnedBy(), state.suppressedLevel(),
                    metricJson(r), state.updatedAt());
            try {
                stateRepository.upsert(row);
            } catch (RuntimeException ex) {
                log.warn("写健康度状态失败 {} {} {}：{}", row.objectKind(), row.objectId(), row.rule(), ex.toString());
            }
            boolean blocking = r.blocking() && HealthLevel.blocksTrading(level);
            tally.blocking = tally.blocking || blocking;
            if (HealthLevel.CRITICAL.equals(r.level())) {
                tally.critical++;
            } else if (HealthLevel.WARN.equals(r.level())) {
                tally.warn++;
            } else if (HealthLevel.WATCH.equals(r.level())) {
                tally.watch++;
            } else if (HealthLevel.UNKNOWN.equals(r.level())) {
                tally.unknown++;
            }
            if (HealthLevel.CRITICAL.equals(level)) {
                tally.effectiveCritical++;
            }
            String stored = storageLevel(level);
            try {
                shadowRepository.insertHealthDetail(batch, r.ruleId(), stored, r.objectKind(), r.objectId(),
                        r.message(), metricJson(r), r.objectKind(), r.objectId(), finiteOrNull(r.kValue()),
                        finiteOrNull(r.pValue()), blocking, decision.state().confirmationCount());
            } catch (RuntimeException ex) {
                log.warn("写健康度明细失败 {}：{}", r.ruleId(), ex.toString());
            }
            try {
                verdictRepository.insert(batch, r.objectKind(), r.objectId(), r.ruleId(), level, blocking,
                        finiteOrNull(r.kValue()), finiteOrNull(r.pValue()), profileVersionOf(r),
                        botParamsVersionOf(r), r.quality(), r.message(), metricJson(r));
            } catch (RuntimeException ex) {
                log.warn("写健康度判定流水失败 {}：{}", r.ruleId(), ex.toString());
            }
        }
    }

    /** okx_health_check.level 的 CHECK 只允许 OK/WARN/FAIL/UNKNOWN，五级要压成四级存。 */
    static String storageLevel(String level) {
        if (HealthLevel.CRITICAL.equals(level)) {
            return "FAIL";
        }
        if (HealthLevel.WARN.equals(level) || HealthLevel.WATCH.equals(level)) {
            return "WARN";
        }
        if (HealthLevel.OK.equals(level)) {
            return "OK";
        }
        return "UNKNOWN";
    }

    private String metricJson(RuleResult r) {
        try {
            return objectMapper.writeValueAsString(r.metric());
        } catch (RuntimeException ex) {
            return "{}";
        }
    }

    private static Double finiteOrNull(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static Integer profileVersionOf(RuleResult r) {
        Object raw = r.metric().get("profileVersion");
        return raw instanceof Number n ? n.intValue() : null;
    }

    private static Integer botParamsVersionOf(RuleResult r) {
        Object raw = r.metric().get("paramsVersion");
        return raw instanceof Number n ? n.intValue() : null;
    }

    // ------------------------------------------------------------------ 采集工具

    /** 交易所侧的一笔真实持仓（SWAP）。 */
    private record ExPos(String instId, boolean longSide, double avgPx, double markPx, double liqPx,
            double contracts, double notionalUsd, double leverage, long openedAtMs) {
    }

    /**
     * 某台机器人自己那条线上的持仓。
     *
     * <p>优先用 {@code /tradingBot/dca/position-details}：它回传的 avgPx 是该机器人这一轮加仓后的
     * 持仓均价，与 tpPx、liqPx 同口径；账户持仓接口不保证把这些仓位列出来。取不到再退回按
     * instId 在账户持仓里找。两处都拿不到就是「看不见仓位」，规则按无持仓处理，不猜。</p>
     */
    private List<ExPos> botPositions(DcaBotRow bot, JsonNode ongoing) {
        String algoId = bot == null ? null : bot.algoId();
        if (algoId == null || algoId.isBlank()) {
            return List.of();
        }
        List<JsonNode> nodes;
        try {
            nodes = martingaleBotService.positions(algoId);
        } catch (RuntimeException ex) {
            log.debug("读取机器人 {} 持仓明细失败：{}", algoId, ex.toString());
            return List.of();
        }
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<ExPos> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node == null) {
                continue;
            }
            String instId = node.path("instId").asString("").trim();
            if (instId.isEmpty()) {
                instId = bot.instId();
            }
            double contracts = absNum(node, "sz");
            double avgPx = absNum(node, "avgPx");
            double notional = absNum(node, "notionalUsd");
            if (!(notional > 0d) && avgPx > 0d && contracts > 0d) {
                notional = contracts * avgPx;
            }
            if (!(avgPx > 0d) && !(notional > 0d)) {
                continue;
            }
            double markPx = absNum(ongoing, "markPx");
            if (!(markPx > 0d)) {
                markPx = lastClose(instId);
            }
            if (!(markPx > 0d)) {
                markPx = avgPx;
            }
            JsonNode params = paramsNode(bot);
            double leverage = absNum(node, "lever");
            if (!(leverage > 0d)) {
                Double fromSnapshot = HealthPlanMath.num(params, "leverage");
                leverage = fromSnapshot == null || !(fromSnapshot > 0d) ? 0d : fromSnapshot;
            }
            String side = HealthPlanMath.text(params, "direction");
            boolean longSide = !"short".equalsIgnoreCase(side);
            out.add(new ExPos(instId, longSide, avgPx, markPx, absNum(node, "liqPx"), contracts, notional,
                    leverage, node.path("cTime").asLong(0L)));
        }
        return out;
    }

    /** 标记价：优先影子引擎本轮抓到的价，其次用持仓行自带的 markPx。 */
    private static double markOf(ShadowPositionRow pos, Map<String, Double> prices) {
        Double live = pos.instId() == null ? null : prices.get(pos.instId());
        if (live != null && live > 0d) {
            return safe(live);
        }
        return pos.markPx() == null ? 0d : safe(pos.markPx());
    }

    /** 影子引擎本轮已知的标记价快照；拿不到时返回空表（不抛，否则整轮失明）。 */
    private Map<String, Double> prices() {
        Map<String, Double> out = new LinkedHashMap<>();
        try {
            for (ShadowPositionRow pos : shadowRepository.openPositions()) {
                if (pos.instId() == null) {
                    continue;
                }
                // lastPrice 返回可空 Double（引擎还没 tick 过、或该币不在本轮价格表里）——直接拆箱会 NPE，
                // 而 NPE 会打断整段循环，让所有持仓一起退回自身 markPx 行，价格快照等于失效。
                Double px = shadowEngine.lastPrice(pos.instId());
                if (px != null && px > 0d) {
                    out.put(pos.instId(), px);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("读取标记价失败，本轮价格以持仓行为准：{}", ex.toString());
        }
        return out;
    }

    /** 账户总权益：真实账户优先，读不到退回影子快照。 */
    private double equityUsd() {
        try {
            RealAccountSource.Funds funds = realAccountSource.funds();
            if (funds.available() && funds.equityUsd() > 0d) {
                return funds.equityUsd();
            }
        } catch (RuntimeException ex) {
            log.debug("读取真实账户权益失败，退回影子快照：{}", ex.toString());
        }
        try {
            PortfolioSnapshotRow row = shadowRepository.latestPortfolio();
            return row == null || row.equityUsd() == null ? 0d : safe(row.equityUsd());
        } catch (RuntimeException ex) {
            return 0d;
        }
    }

    private RealAccountSource.Funds realFundsOrNull() {
        try {
            return realAccountSource.funds();
        } catch (RuntimeException ex) {
            log.debug("读取真实账户资金失败，回撤退回影子账本口径：{}", ex.toString());
            return null;
        }
    }

    /** 全账户保证金占用（影子账本的未平仓保证金之和）。 */
    private double totalMarginUsd() {
        try {
            return shadowRepository.totalOpenMargin();
        } catch (RuntimeException ex) {
            return 0d;
        }
    }

    private long runningBackfills() {
        try {
            return shadowRepository.countRunningBackfills();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    /** 接口计数按端点组拆开：[行情总数, 行情失败, 交易总数, 交易失败]。 */
    private long[] apiCounts() {
        try {
            return shadowRepository.apiOutcomeCountsByGroup(60);
        } catch (RuntimeException ex) {
            return new long[] {0L, 0L, 0L, 0L};
        }
    }

    /** 交易所标记价自身的时间戳（instId → ts）；失败返回空表，规则会退回 K 线时间。 */
    private Map<String, Long> markTimes() {
        Map<String, Long> out = new LinkedHashMap<>();
        try {
            List<JsonNode> nodes = okxApiClient.getMarkPrices("SWAP", null);
            if (nodes != null) {
                for (JsonNode node : nodes) {
                    if (node == null) {
                        continue;
                    }
                    String instId = node.path("instId").asString("").trim();
                    long ts = node.path("ts").asLong(0L);
                    if (!instId.isEmpty() && ts > 0L) {
                        out.put(instId, ts);
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.debug("读取标记价时间失败，本轮回退到 K 线时间：{}", ex.toString());
        }
        return out;
    }

    private record Stop(double price) {
    }

    /** 止损保护扫描结果；verified=false 表示本轮没查成，不能把「没查到」当成「没有」。 */
    private record ProtectionScan(Map<String, Stop> stops, boolean verified) {
    }

    /** 扫描当前挂单与条件单，按 方向 归拢保护性止损价。 */
    private ProtectionScan protectionScan() {
        Map<String, Stop> stops = new LinkedHashMap<>();
        boolean verified = true;
        try {
            List<JsonNode> orders = tradeClient.pendingOrders("SWAP");
            if (orders == null) {
                verified = false;
            } else {
                for (JsonNode order : orders) {
                    collectStop(stops, order, "", "", "");
                }
            }
        } catch (RuntimeException ex) {
            log.debug("读取交易所普通挂单失败，本轮止损保护未核实：{}", ex.toString());
            verified = false;
        }
        // 普通 orders-pending 不返回条件单/止盈止损单；只查它会得出「所有真实仓都没有止损」的假警报。
        // 只有普通挂单与三类策略委托都查成功，verified 才为 true；任一失败都报 UNKNOWN 而不是「无保护」。
        for (String ordType : List.of("conditional", "oco", "trigger")) {
            try {
                List<JsonNode> algos = tradeClient.pendingAlgoOrders("SWAP", ordType);
                if (algos == null) {
                    verified = false;
                } else {
                    for (JsonNode algo : algos) {
                        collectStop(stops, algo, "", "", "");
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("读取交易所策略委托 {} 失败，本轮止损保护未核实：{}", ordType, ex.toString());
                verified = false;
            }
        }
        return new ProtectionScan(stops, verified);
    }

    private static void collectStop(Map<String, Stop> stops, JsonNode node, String parentInstId,
            String parentSide, String parentPosSide) {
        if (node == null) {
            return;
        }
        String instId = node.path("instId").asString("").trim();
        if (instId.isEmpty()) {
            instId = parentInstId;
        }
        String side = node.path("side").asString("").trim().toLowerCase();
        if (side.isEmpty()) {
            side = parentSide;
        }
        String posSide = node.path("posSide").asString("").trim().toLowerCase();
        if (posSide.isEmpty()) {
            posSide = parentPosSide;
        }
        String ordType = node.path("ordType").asString("").trim().toLowerCase();
        String sl = node.path("slTriggerPx").asString("").trim();
        boolean stopLike = ordType.contains("conditional") || ordType.contains("oco")
                || ordType.contains("stop") || ordType.contains("trigger") || !sl.isEmpty();
        if (stopLike && !instId.isEmpty()) {
            String pxText = !sl.isEmpty() ? sl : node.path("triggerPx").asString("").trim();
            if (pxText.isEmpty() && (ordType.contains("conditional") || ordType.contains("oco")
                    || ordType.contains("stop") || ordType.contains("trigger"))) {
                pxText = node.path("price").asString("").trim();
            }
            double px = 0d;
            try {
                px = Double.parseDouble(pxText);
            } catch (RuntimeException ignored) {
                px = 0d;
            }
            String dir = "long".equals(posSide) || "short".equals(posSide) ? posSide
                    : "sell".equals(side) ? "long" : "buy".equals(side) ? "short" : "";
            if (px > 0d && !dir.isEmpty()) {
                String key = instId + "|" + dir;
                Stop prev = stops.get(key);
                if (prev == null) {
                    stops.put(key, new Stop(px));
                } else if ("long".equals(dir) ? px > prev.price() : px < prev.price()) {
                    stops.put(key, new Stop(px));
                }
            }
        }
        JsonNode attached = node.path("attachAlgoOrds");
        if (attached != null && attached.isArray()) {
            for (JsonNode child : attached) {
                collectStop(stops, child, instId, side, posSide);
            }
        }
    }

    /** 交易所侧持仓；读不到就返回空表——机器人规则会退化成「看不到持仓」而非「持仓安全」。 */
    private List<ExPos> exchangePositions() {
        List<ExPos> out = new ArrayList<>();
        List<JsonNode> nodes;
        try {
            nodes = tradeClient.positions("SWAP");
        } catch (RuntimeException ex) {
            log.debug("读取交易所持仓失败，本轮机器人侧按无持仓处理：{}", ex.toString());
            return out;
        }
        if (nodes == null) {
            return out;
        }
        for (JsonNode node : nodes) {
            if (node == null) {
                continue;
            }
            String instId = node.path("instId").asString("").trim();
            double contracts = absNum(node, "pos");
            if (instId.isEmpty() || !(contracts > 0d)) {
                continue;
            }
            String posSide = node.path("posSide").asString("").trim();
            boolean longSide = !"short".equalsIgnoreCase(posSide);
            double markPx = absNum(node, "markPx");
            double notional = absNum(node, "notionalUsd");
            if (!(notional > 0d) && markPx > 0d) {
                notional = contracts * markPx;
            }
            out.add(new ExPos(instId, longSide, absNum(node, "avgPx"), markPx, absNum(node, "liqPx"),
                    contracts, notional, absNum(node, "lever"), node.path("cTime").asLong(0L)));
        }
        return out;
    }

    /** 官方 ongoing 列表；失败返回空表，让「消失」判断依赖对账而非本轮网络状况。 */
    private List<JsonNode> ongoingQuietly() {
        try {
            List<JsonNode> nodes = martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA);
            return nodes == null ? List.of() : nodes;
        } catch (RuntimeException ex) {
            log.debug("读取官方机器人列表失败，本轮不做消失判定：{}", ex.toString());
            return List.of();
        }
    }

    private static Map<String, JsonNode> indexByAlgoId(List<JsonNode> nodes) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (JsonNode node : nodes) {
            if (node == null) {
                continue;
            }
            String algoId = node.path("algoId").asString("").trim();
            if (!algoId.isEmpty()) {
                out.put(algoId, node);
            }
        }
        return out;
    }

    /** 某机器人的加仓成交价序列；拿不到返回空表（子订单规则随之退成 OK，不猜）。 */
    private List<Double> subOrderFills(String algoId) {
        if (algoId == null || algoId.isBlank()) {
            return List.of();
        }
        List<JsonNode> orders;
        try {
            orders = martingaleBotService.currentCycleSubOrders(algoId);
        } catch (RuntimeException ex) {
            return List.of();
        }
        if (orders == null || orders.isEmpty()) {
            return List.of();
        }
        List<Double> fills = new ArrayList<>();
        for (JsonNode order : orders) {
            if (order == null) {
                continue;
            }
            double px = absNum(order, "fillPx");
            if (!(px > 0d)) {
                px = absNum(order, "avgPx");
            }
            if (!(px > 0d)) {
                px = absNum(order, "avgFillPx");
            }
            if (px > 0d) {
                fills.add(px);
            }
        }
        return fills;
    }

    /** 解析机器人建仓参数快照；JSON 坏了按「没有快照」处理，由规则层判 UNKNOWN。 */
    private JsonNode paramsNode(DcaBotRow bot) {
        String json = bot.paramsSnapshot();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (RuntimeException ex) {
            log.debug("机器人 {} 参数快照无法解析：{}", bot.algoId(), ex.toString());
            return null;
        }
    }

    /**
     * 该币画像的可信度快评。
     *
     * <p>这里只区分三档：没有画像 / 数据不足 / 正常。更细的判定（CONFLICT 等）留给规则层——
     * 采集层把「我拿到的数据有多旧」说清楚，规则层决定这个旧数据能支持到哪一级结论。</p>
     */
    private String coinQuality(CoinProfile profile, long lastKlineTsMs, long nowMs) {
        if (profile == null || profile.insufficient() || !profile.sigmaUsable()) {
            return DataQuality.PARTIAL;
        }
        if (lastKlineTsMs <= 0L) {
            return DataQuality.PARTIAL;
        }
        if (nowMs - lastKlineTsMs > klineDelayedMs) {
            return DataQuality.DELAYED;
        }
        return DataQuality.GOOD;
    }

    /**
     * 去掉快照里的绝对止盈价 tpPrice，只保留比例口径的 tpPct。
     *
     * <p>tpPrice 必须配一个可对标的均价才有意义：没有持仓就没有那个均价，硬折算出来的比例
     * 会随现价漂移（现价比建仓价低 15% 时，0.3% 的止盈会被算成 18%），让 DCA_TP_FIT 得出
     * 「止盈远远覆盖成本」的假安全结论。宁可让规则按「止盈不可知」处理，也不编一个比例。</p>
     */
    private JsonNode withoutTpPrice(JsonNode params) {
        if (params == null || !params.isObject() || !params.has("tpPrice")) {
            return params;
        }
        try {
            Map<String, Object> fields = objectMapper.convertValue(params, Map.class);
            if (fields == null || fields.remove("tpPrice") == null) {
                return params;
            }
            fields.put("tpPriceOmitted", "NO_POSITION");
            return objectMapper.readTree(objectMapper.writeValueAsString(fields));
        } catch (RuntimeException ex) {
            log.debug("快照去掉 tpPrice 失败，按原样使用：{}", ex.toString());
            return params;
        }
    }

    /**
     * 该币最新一根已收盘 1m K 线的收盘价；取不到返回 0。
     *
     * <p>只用于给「没有持仓、也没有影子价」的机器人补一个层位锚点：锚点必须是价格，
     * 而这里用最新成交价而不是标记价——层位是按成交价挂的，锚点对不上会让层距算错一整档。</p>
     */
    private double lastClose(String instId) {
        if (instId == null || instId.isBlank()) {
            return 0d;
        }
        try {
            List<KlineRow> rows = klineRepository.query(instId, "1m", KlineType.CANDLE.name(), null, null, 1,
                    true);
            if (rows == null || rows.isEmpty()) {
                return 0d;
            }
            Double close = rows.get(0).close();
            return close == null || !(close > 0d) || !Double.isFinite(close) ? 0d : close;
        } catch (RuntimeException ex) {
            log.debug("读取 {} 最新收盘价失败：{}", instId, ex.toString());
            return 0d;
        }
    }

    private long lastKlineTs(String instId) {
        if (instId == null || instId.isBlank()) {
            return 0L;
        }
        try {
            Long ts = klineRepository.maxTs(KlineType.CANDLE.name(), instId, "1m");
            return ts == null ? 0L : ts;
        } catch (RuntimeException ex) {
            return 0L;
        }
    }

    private Long nextFundingTimeMs(String instId) {
        try {
            List<FundingRateRow> rows = fundingRateRepository.query(instId, null, null, 1, true);
            return rows.isEmpty() ? null : rows.get(0).nextFundingTimeMs();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 维持保证金率；查不到用交易所通用下限兜底（不用 0：0 会把强平价算到无穷远）。 */
    private double mmrOf(String instId, double contracts) {
        if (instId == null || instId.isBlank()) {
            return StressEngine.DEFAULT_MMR;
        }
        try {
            OptionalDouble mmr = positionTierService.mmrFor(instId, contracts);
            if (mmr.isPresent() && Double.isFinite(mmr.getAsDouble()) && mmr.getAsDouble() > 0d) {
                return mmr.getAsDouble();
            }
        } catch (RuntimeException ex) {
            log.debug("查询 {} 维持保证金率失败：{}", instId, ex.toString());
        }
        return StressEngine.DEFAULT_MMR;
    }

    /** 持仓折算成张数（stress 与 mmr 分档都按张数走）。没有 ctVal 时按 1 张 = 1 币兜底。 */
    private static double contracts(double notionalUsd, double markPx, CoinProfile profile) {
        if (!(notionalUsd > 0d) || !(markPx > 0d)) {
            return 0d;
        }
        double ctVal = profile == null || profile.ctVal() == null || profile.ctVal() <= 0d
                ? 1d
                : profile.ctVal();
        return notionalUsd / (ctVal * markPx);
    }

    /** 吃单费率：取策略默认参数里的费率，取不到用 0.0005（官方 VIP0 吃单）。 */
    private double feeTaker() {
        try {
            StrategyParams params = shadowEngine.defaultParams();
            if (params != null && params.feeTaker() > 0d) {
                return params.feeTaker();
            }
        } catch (RuntimeException ex) {
            log.debug("读取默认费率失败：{}", ex.toString());
        }
        return 0.0005d;
    }

    private static double absNum(JsonNode node, String field) {
        if (node == null) {
            return 0d;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return 0d;
        }
        double num;
        if (value.isNumber()) {
            num = value.asDouble();
        } else {
            String raw = value.asString("").trim();
            if (raw.isEmpty()) {
                return 0d;
            }
            try {
                num = Double.parseDouble(raw);
            } catch (NumberFormatException ex) {
                return 0d;
            }
        }
        if (!Double.isFinite(num)) {
            return 0d;
        }
        return Math.abs(num);
    }

    private static double positive(double value, double fallback) {
        return Double.isFinite(value) && value > 0d ? value : fallback;
    }

    private static double safe(double value) {
        return Double.isFinite(value) ? value : 0d;
    }

    /**
     * 可空版本：画像里的可选指标（er30m/er4h 等）在样本不足时是 null。
     *
     * <p>直接传给 {@link #safe(double)} 会在调用点自动拆箱抛 NPE，而调用点被整段 try/catch 包着，
     * 结果是<b>整个币的所有规则一起变成「采集异常」</b>—— 一个可选指标缺失把强平距离这种关键规则
     * 一起拖成 UNKNOWN，正是方案里 G1「数据先行」要避免的误伤。所以这里单独提供一个收 null 的重载。</p>
     */
    private static double safe(Double value) {
        return value == null ? Double.NaN : safe(value.doubleValue());
    }

    private static String fmt(double value) {
        if (!Double.isFinite(value)) {
            return "—";
        }
        return Math.abs(value - Math.rint(value)) < DRIFT_TOLERANCE
                ? String.valueOf((long) Math.rint(value))
                : String.valueOf(Math.round(value * 10_000d) / 10_000d);
    }
}
