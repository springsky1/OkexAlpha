package com.okexalpha.service.strategy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.BacktestResultRow;
import com.okexalpha.domain.BacktestRunRow;
import com.okexalpha.domain.Bar;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.ConflictException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.domain.FundingRateRow;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.FundingRateRepository;
import com.okexalpha.repository.MinOrderRepository;
import com.okexalpha.repository.PositionTierRepository;
import com.okexalpha.strategy.engine.BacktestMetrics;
import com.okexalpha.strategy.engine.BotMode;
import com.okexalpha.strategy.engine.BacktestOutcome;
import com.okexalpha.strategy.engine.ContractSpec;
import com.okexalpha.strategy.engine.EngineConfig;
import com.okexalpha.strategy.engine.FundingPoint;
import com.okexalpha.strategy.engine.LayerStepMode;
import com.okexalpha.strategy.engine.MarginTier;
import com.okexalpha.strategy.engine.MartingaleBacktester;
import com.okexalpha.strategy.engine.ParamRanges;
import com.okexalpha.strategy.engine.ParamSampler;
import com.okexalpha.strategy.engine.PriceBar;
import com.okexalpha.strategy.engine.ShadowMath;
import com.okexalpha.strategy.engine.ShadowSizing;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.web.dto.BacktestRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 回测服务（阶段 C / P1）。
 *
 * <p>两阶段寻优，单实例同一时间只允许一个批次（回测是 CPU 密集，串行更容易解释吞吐）：</p>
 * <ol>
 *   <li><b>COARSE</b>：每个币序列只读一次，对抽样出的 N 个参数组合分别跑「样本内（前 70% 区间）」
 *       与「样本外（后 30% 区间）」，得到每组合的跨币聚合指标并按 score 排序；</li>
 *   <li><b>REFINE</b>：对 Top-N 组合逐币跑全区间，落单币明细；冠军组合额外落逐笔成交与资金曲线。</li>
 * </ol>
 *
 * <p>score = 1.0×min(样本外收益, 50) + 0.3×样本外超额收益 − 0.5×样本外回撤 − 2.0×min(强平次数, 5)。
 * 旧公式（0.6×IS超额 + 0.4×OOS超额 − 0.3×IS回撤）不看绝对收益、也完全不看强平次数，于是两件事同时发生：
 * ① 整批 4000 组全是负收益时，排序只是在挑"哪个亏得少"，冠军的 net_pnl_pct 是 −274%；
 * ② 强平合计 92.8 万次仍是判定硬条件却不参与排序，610 个带强平的组合排在前面。
 * 新公式把样本外绝对收益当主项（封顶 50 防小币极值噪声），强平按次重罚，超额只做同分时的 tiebreak。</p>
 */
@Service
public class BacktestService {

    private static final Logger log = LoggerFactory.getLogger(BacktestService.class);

    /** 未指定区间时的默认窗口：90 天。 */
    private static final long DEFAULT_WINDOW_MS = 90L * 86_400_000L;
    private static final long MIN_WINDOW_MS = 7L * 86_400_000L;
    /** 样本内占比（其余为样本外验证段）。 */
    private static final double IN_SAMPLE_RATIO = 0.7d;
    /** 判定 CANDIDATE 所需的最少总成交笔数（否则样本太少不足信）。 */
    private static final int MIN_TRADES = 10;
    /** OOS 段最少成交笔数（方案 §2.7：648 组参数 × 90 天，噪声也能凑出"OOS 为正"）。 */
    private static final int MIN_OOS_TRADES = 30;
    /**
     * OOS 成交笔数占 IS 成交笔数的下限：样本外没真的跑起来就不算验证过。
     *
     * <p>绝对下限 30 笔管不住「样本内几千笔、样本外几十笔」：实测 run 961 唯一的候选覆盖 40 币，
     * 样本内 2961 笔、样本外只有 267 笔（比值 0.09），样本外几乎没开过仓，"OOS 为正"是极少数币的运气。
     * OOS 段本身占回放窗口的 30%（{@link #IN_SAMPLE_RATIO}=0.7），成交笔数按比例应落在 0.4 左右，
     * 取 0.2 留一倍余量。实测合格批次该比值是 0.50~0.76，不会被误伤。</p>
     */
    private static final double MIN_OOS_TRADE_RATIO = 0.2d;
    /**
     * 样本外段的**最低 K 线根数**：样本外只有几十根 bar 时跑出来的收益是噪声，不是验证。
     *
     * <p>实测 run 962（40 币池的 40–80 段）：120 币里只有 30 个币在 cut 之后还有 1H bar，
     * 该池 40 个币里只有 2 个；其余币的「样本外」是「数据在 cut 之后就断了」，
     * 却照样进 OOS 分母（{@code addOutOfSample} 原来只看 {@code outOfSample.size() >= 2}），
     * 于是整批判 REJECT —— 被否掉的是币池的数据完整性，不是策略。</p>
     */
    static final int MIN_OOS_BARS = 100;
    /**
     * 样本外根数占样本内根数的下限：检验「cut 之后是不是整段都有数据」，而不是只有末尾几根。
     *
     * <p>OOS 段占回放窗口 30%、IS 占 70%，数据完整时该比值应在 0.4 左右；取 0.2 留一倍余量，
     * 只淘汰「断档一半以上」的币（增量同步只补尾部时，中间整段空洞就落在这个区间）。</p>
     */
    static final double MIN_OOS_BAR_RATIO = 0.2d;
    /**
     * 整批**样本外有效币数占比**的下限：低于这个比例时，样本外统计量不代表这批参数，
     * 整批判 {@code INSUFFICIENT}（数据缺口）而不是 {@code REJECT}（策略不合格）。
     */
    static final double MIN_OOS_COVERAGE_RATIO = 0.5d;
    /** OOS 段最大回撤上限（%）：马丁的回撤是收敛型亏损的先行指标。 */
    private static final double MAX_OOS_DRAWDOWN_PCT = 25d;
    /** IS 段最大回撤上限（%）：原来只卡 OOS 回撤，样本内 40%+ 回撤的杠杆组合照样能拿第一。 */
    private static final double MAX_IS_DRAWDOWN_PCT = 40d;
    /**
     * 风险调整闸：样本内收益 / 样本内最大回撤 的下限。
     *
     * <p>回撤上限是绝对闸，管不住「贴着上限」的组合：实测 run 953/954 唯一的 3 个候选是
     * 样本内 +0.46%、最大回撤 39.02%（Calmar ≈ 0.01）——拿 39% 的回撤换 0.46% 的收益，
     * 是纯方差而不是策略。加这条相对闸后，同一个 648 组网格在 120 币上的候选从 3 降到 0，
     * 而 538 币批次仍有 77 个候选（该闸只淘汰收益与回撤严重不匹配的）。</p>
     */
    private static final double MIN_IN_SAMPLE_CALMAR = 0.1d;

    /**
     * 强平闸门的「每币允许次数」：{@code coins × 该系数}，下限 1 次、上限 5 次。
     *
     * <p>旧口径要求 {@code liquidations == 0}，在 1m bar × 500+ 币的全域回放里等于「永不出候选」：
     * 实测 run 947 的 4000 组参数 100% 至少强平一次、run 949 的 648 组里 627 组有强平。
     * 强平一次是策略在这种波动下的正常损耗，强平次数相对币数失控才是结构性缺陷，
     * 所以改成按覆盖币数比例放宽，仍然拒绝「大面积爆仓」的参数。</p>
     */
    private static final double MAX_LIQUIDATIONS_PER_COIN = 0.05d;
    /**
     * 单次回测的币数上限（护栏，不是业务上限）：当前库内 live SWAP 全量 543 个，600 覆盖全市场。
     * 全量跑一次是小时级任务，耗时与币数线性相关，页面会按实测吞吐给出预估。
     */
    static final int MAX_COINS = 600;
    /** 提升策略时抽样多少币算推荐资金：够代表性即可，不随全量币数放大查询。 */
    static final int CAPITAL_SAMPLE_COINS = 60;
    /** 未显式给账户权益时，按「首层保证金 × 该层数」估：默认 8 层马丁对应的账户规模。 */
    private static final int DEFAULT_ACCOUNT_LAYERS = 8;
    /**
     * 提升为候选策略时额外要求的 OOS 回撤上限（%）：判定放宽到 {@code profitable || beatsHold} 之后，
     * 提升这一步必须比判定更严，否则「带一点超额的小亏组合」会被直接推成影子策略。
     */
    static final double PROMOTE_MAX_OOS_DRAWDOWN_PCT = 15d;

    private final BacktestRepository repository;
    private final BacktestSeriesLoader loader;
    private final ObjectMapper objectMapper;
    private final OkxProperties properties;
    private final AsyncTaskExecutor executor;
    private final FundingRateRepository fundingRepository;
    private final MinOrderRepository minOrderRepository;
    private final PositionTierRepository positionTierRepository;

    public BacktestService(BacktestRepository repository, BacktestSeriesLoader loader, ObjectMapper objectMapper,
            OkxProperties properties, @Qualifier("strategyBacktestExecutor") AsyncTaskExecutor executor,
            FundingRateRepository fundingRepository, MinOrderRepository minOrderRepository,
            PositionTierRepository positionTierRepository) {
        this.repository = repository;
        this.loader = loader;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.executor = executor;
        this.fundingRepository = fundingRepository;
        this.minOrderRepository = minOrderRepository;
        this.positionTierRepository = positionTierRepository;
    }

    // ------------------------------------------------------------------ 提交

    public long submit(BacktestRequest request) {
        if (repository.countActive() > 0) {
            throw new ConflictException("another backtest is running; wait for it or POST /api/v1/strategy/backtests/{id}/cancel");
        }
        Plan plan = plan(request);
        String requestJson = objectMapper.writeValueAsString(plan.request());
        long runId = repository.createRun(plan.strategyId(), plan.label(), plan.bar(), plan.startMs(), plan.endMs(),
                requestJson, plan.coins().size(), plan.combos().size());
        log.info("backtest {} submitted: {} coin(s) x {} combo(s), bar={}, window=[{}, {}]", runId,
                plan.coins().size(), plan.combos().size(), plan.bar(), plan.startMs(), plan.endMs());
        executor.execute(() -> run(runId, plan));
        return runId;
    }

    private Plan plan(BacktestRequest request) {
        String bar = request.bar() == null || request.bar().isBlank() ? "1m" : request.bar().trim();
        try {
            Bar.fromCode(bar);
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("invalid bar: " + bar);
        }
        long endMs = request.endMs() != null ? request.endMs() : System.currentTimeMillis();
        long startMs = request.startMs() != null ? request.startMs() : endMs - DEFAULT_WINDOW_MS;
        if (startMs >= endMs) {
            throw new BadRequestException("startMs must be < endMs");
        }
        if (endMs - startMs < MIN_WINDOW_MS) {
            throw new BadRequestException("backtest window too short: need at least 7 days");
        }
        long cutMs = startMs + Math.round((endMs - startMs) * IN_SAMPLE_RATIO);

        int coinLimit = clamp(request.coinLimit() == null ? 12 : request.coinLimit(), 1, MAX_COINS);
        List<String> coins = new ArrayList<>();
        if (request.instIds() != null) {
            for (String id : request.instIds()) {
                if (id != null && !id.isBlank() && !coins.contains(id.trim())) {
                    coins.add(id.trim());
                }
            }
        }
        if (coins.isEmpty()) {
            coins.addAll(loader.liveSwaps(coinLimit));
        }
        if (coins.isEmpty()) {
            throw new BadRequestException("no instrument to backtest: run POST /api/v1/sync/instruments first");
        }
        if (coins.size() > MAX_COINS) {
            coins = new ArrayList<>(coins.subList(0, MAX_COINS));
        }

        // 显式给了首层保证金就是硬约束（超预算直接拒），没给才允许按每币预算自动夹紧。
        boolean marginExplicit = request.marginUsd() != null && request.marginUsd() > 0;
        double requestedMarginUsd = marginExplicit ? request.marginUsd()
                : properties.strategy().trading().capitalPerCoinUsd() > 0
                        ? properties.strategy().trading().capitalPerCoinUsd()
                        : 100d;
        double marginUsd = requestedMarginUsd;
        int maxHoldHours = clamp(request.maxHoldHours() == null ? 48 : request.maxHoldHours(), 1, 24 * 30);
        double fundingPct = request.fundingPer8hPct() == null ? 0.01d : Math.max(0d, request.fundingPer8hPct());

        // 账户权益：加仓闸门用「已用保证金 + 新层 <= 权益 × 95%」判断这一层开不开。
        // 没给就按「首层保证金 × 8 层 × 币数」估：每个币是独立回放的，权益也必须跟着币数放大，
        // 否则 perCoinBudget = 权益 ÷ 币数 会被稀释到低于单币首层保证金——20 币时每币只剩 40U，
        // 首层却要 100U 保证金，开局就超配（实测 1H 20 币 648 组 IS 收益全为负 −116%~−28%，
        // 同一网格单币回测有 134 组 IS 为正，收益差异全部来自这个口径）。
        double accountCapitalUsd = request.accountCapitalUsd() != null && request.accountCapitalUsd() > 0
                ? request.accountCapitalUsd()
                : marginUsd * DEFAULT_ACCOUNT_LAYERS * Math.max(1, coins.size());

        // 共享账户按币数分摊：每个币的加仓闸门只看自己分到的那一份，否则 N 个币各按全额权益判断，
        // 加起来的敞口就是账户的 N 倍（这是旧口径下 500 币批次"必爆"的根因之一）。
        double perCoinBudgetUsd = accountCapitalUsd / Math.max(1, coins.size());
        // 首层保证金不能超过这一币分到的预算：否则「每币 7U 预算却下 20U 首层」，
        // 回放一开始就超配，回撤必然 45%+，任何判据都救不回来（run 955 实测 120 币 0 候选、
        // run 956 同参数 40 币 4 候选，差别全在每币预算 7.14U vs 21.41U）。
        if (marginUsd > perCoinBudgetUsd) {
            if (marginExplicit) {
                throw new BadRequestException("首层保证金 " + round2(marginUsd) + "U 超过每币预算 "
                        + round2(perCoinBudgetUsd) + "U（账户权益 " + round2(accountCapitalUsd) + "U ÷ "
                        + coins.size() + " 币）：请下调 marginUsd 或减少币数，否则回测开局就超配");
            }
            // 自动口径要留出加仓空间：把每币预算按 8 层摊开，而不是把首层顶满预算——
            // 顶满的话「已用保证金 + 新层 <= 预算 × 95%」恒不成立，马丁退化成只开一层的裸仓，
            // 回测出来的收益/回撤与真实机器人（层数可配到 8 层）完全不是一个东西。
            double autoMargin = perCoinBudgetUsd / DEFAULT_ACCOUNT_LAYERS;
            marginUsd = Math.min(requestedMarginUsd, Math.max(autoMargin, ShadowSizing.MIN_DCA_INIT_MARGIN_USD));
            if (marginUsd > perCoinBudgetUsd) {
                // 连平台最小一手都放不进每币预算：这不是能靠自动推导救回来的场景，
                // 悄悄按最小手跑只会得到一整批超配结果，必须让调用方减少币数。
                throw new BadRequestException("账户权益 " + round2(accountCapitalUsd) + "U 分摊到 " + coins.size()
                        + " 币后每币只有 " + round2(perCoinBudgetUsd) + "U，低于平台最小首层保证金 "
                        + round2(ShadowSizing.MIN_DCA_INIT_MARGIN_USD) + "U：请减少币数（或提高 accountCapitalUsd）");
            }
            log.warn("backtest margin auto-derived {} -> {} (per-coin budget {} = accountCapital {} / {} coins, "
                            + "{} layers)", round2(requestedMarginUsd), round2(marginUsd), round2(perCoinBudgetUsd),
                    round2(accountCapitalUsd), coins.size(), DEFAULT_ACCOUNT_LAYERS);
        }

        StrategyParams base;
        try {
            base = new StrategyParams(StrategyParams.LONG, marginUsd, 5, 5, 2.5d, 1.0d, 2.0d, 25.0d, maxHoldHours,
                    properties.strategy().trading().feeTaker(), properties.strategy().trading().feeMaker(), fundingPct,
                    properties.strategy().trading().slippageBps(), accountCapitalUsd);
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException(ex.getMessage());
        }

        // 策略形态：LOCAL = 本地马丁回放；CONTRACT_DCA = OKX 合约马丁机器人。
        // 机器人形态强制「首层等差加仓 + 每层只开平台最小张数」，否则回测出的层位/张数与真实机器人对不上。
        BotMode bot = BotMode.of(request.bot());
        boolean minLotOnly = Boolean.TRUE.equals(request.minLotOnly()) || bot.bot();
        double pxStepsMult = request.pxStepsMult() == null ? 1d : request.pxStepsMult();
        if (!Double.isFinite(pxStepsMult) || pxStepsMult <= 0d) {
            throw new BadRequestException("pxStepsMult must be a finite number > 0");
        }

        long seed = request.seed() == null ? 20261101L : request.seed();

        // 可选的自定义参数范围：先校验，再按范围展开网格，最后仍按 want 抽样（保证复现性）
        ParamRanges ranges = request.ranges();
        int rangeCombos = 0;
        boolean rangeTruncated = false;
        List<StrategyParams> grid;
        if (ranges == null) {
            grid = ParamSampler.grid(base);
        } else {
            try {
                ranges.validate();
            } catch (IllegalArgumentException ex) {
                throw new BadRequestException(ex.getMessage());
            }
            rangeCombos = ranges.combos();
            grid = ParamSampler.grid(base, ranges);
            // 只有网格展开护栏（ParamRanges.DEFAULT_EXPAND_LIMIT）还会截断；组合数本身已无上限
            rangeTruncated = rangeCombos > grid.size();
            if (rangeTruncated) {
                log.info("backtest param ranges expand to {} combo(s), grid capped at {} by the expand limit",
                        rangeCombos, grid.size());
            }
        }
        int want = wantCombos(request.combos(), properties.strategy().backtest().defaultSampleSize(),
                properties.strategy().backtest().maxCombos(), grid.size());
        List<StrategyParams> combos = ParamSampler.sample(grid, want, seed);
        int topN = clamp(request.topN() == null ? 5 : request.topN(), 1, 20);

        Map<String, Object> requestMap = new LinkedHashMap<>();
        requestMap.put("instIds", coins);
        requestMap.put("bar", bar);
        requestMap.put("startMs", startMs);
        requestMap.put("endMs", endMs);
        requestMap.put("inSampleCutMs", cutMs);
        requestMap.put("combos", combos.size());
        requestMap.put("topN", topN);
        requestMap.put("marginUsd", marginUsd);
        requestMap.put("accountCapitalUsd", accountCapitalUsd);
        requestMap.put("perCoinBudgetUsd", round2(perCoinBudgetUsd));
        requestMap.put("maxHoldHours", maxHoldHours);
        requestMap.put("fundingPer8hPct", fundingPct);
        requestMap.put("feeTaker", properties.strategy().trading().feeTaker());
        requestMap.put("feeMaker", properties.strategy().trading().feeMaker());
        requestMap.put("slippageBps", properties.strategy().trading().slippageBps());
        requestMap.put("seed", seed);
        requestMap.put("minLotOnly", minLotOnly);
        requestMap.put("bot", bot.name());
        requestMap.put("layerStepMode", bot.layerStepMode().name());
        requestMap.put("pxStepsMult", pxStepsMult);
        if (bot.bot()) {
            requestMap.put("algoOrdType", bot.algoOrdType());
        }
        if (ranges != null) {
            requestMap.put("paramRanges", rangeMap(ranges));
            requestMap.put("rangeCombos", rangeCombos);
            requestMap.put("rangeTruncated", rangeTruncated);
        }

        return new Plan(bar, startMs, endMs, cutMs, marginUsd, accountCapitalUsd, perCoinBudgetUsd, topN, coins, combos,
                requestMap, request.label(), request.strategyId(), minLotOnly, bot, pxStepsMult);
    }

    /** 把自定义范围转成可 JSON 化的 map（写进 requestJson，便于日后对照复现）。 */
    private static Map<String, Object> rangeMap(ParamRanges ranges) {
        Map<String, Object> out = new LinkedHashMap<>();
        putRange(out, "leverage", ranges.leverage());
        putRange(out, "maxLayers", ranges.maxLayers());
        putRange(out, "layerStepPct", ranges.layerStepPct());
        putRange(out, "layerScale", ranges.layerScale());
        putRange(out, "takeProfitPct", ranges.takeProfitPct());
        putRange(out, "stopLossPct", ranges.stopLossPct());
        out.put("sides", ranges.sides().isEmpty()
                ? List.of(StrategyParams.LONG, StrategyParams.SHORT) : ranges.sides());
        return out;
    }

    private static void putRange(Map<String, Object> target, String name, ParamRanges.Range range) {
        if (range == null) {
            target.put(name, null);
            return;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("min", range.min());
        value.put("max", range.max());
        value.put("step", range.step());
        target.put(name, value);
    }

    // ------------------------------------------------------------------ 执行

    private void run(long runId, Plan plan) {
        try {
            repository.markRunning(runId);
            List<StrategyParams> combos = plan.combos();
            int n = combos.size();
            Aggregate[] totals = new Aggregate[n];
            for (int i = 0; i < n; i++) {
                totals[i] = new Aggregate();
            }
            AtomicInteger coinDone = new AtomicInteger();
            // 首层名义够不到最小一手而被跳过的「币×组合」评估数：> 0 说明这批参数的资金假设与真实下单量脱节
            AtomicInteger untradable = new AtomicInteger();
            // 样本外数据不够（cut 之后断档）而被排除在 OOS 统计之外的币数：整批覆盖不足时判 INSUFFICIENT，
            // 而不是把这批参数判成 REJECT——被否掉的是币池的数据完整性，不是策略。
            AtomicInteger oosSkipped = new AtomicInteger();
            // 按波次提交：每个币的 1m 序列要常驻内存，600 个币一次性并发会把堆打爆，
            // 也会顶穿 executor 队列。波大小 = 回测线程数，行为与线程池直接跑等价。
            int wave = Math.max(1, properties.strategy().backtest().threads());
            List<String> coins = plan.coins();
            for (int from = 0; from < coins.size(); from += wave) {
                List<CompletableFuture<Void>> futures = new ArrayList<>(wave);
                for (String instId : coins.subList(from, Math.min(coins.size(), from + wave))) {
                    futures.add(CompletableFuture.runAsync(
                            () -> coarsePass(runId, plan, instId, combos, totals, coinDone, untradable, oosSkipped),
                            executor));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                if (canceled(runId)) {
                    break;
                }
            }
            if (canceled(runId)) {
                log.info("backtest {} canceled during coarse pass", runId);
                return;
            }

            if (untradable.get() > 0) {
                log.warn("backtest {} skipped {} coin×combo evaluation(s): 首层名义低于最小下单名义，"
                        + "这类组合在影子/实盘同样开不出首仓", runId, untradable.get());
            }
            if (oosSkipped.get() > 0) {
                log.warn("backtest {} skipped OOS for {} of {} coin(s): cut 之后的数据不足 {} 根 1m bar",
                        runId, oosSkipped.get(), coins.size(), MIN_OOS_BARS);
            }
            List<Ranked> ranked = rank(combos, totals, plan.accountCapitalUsd(), plan.perCoinBudgetUsd());
            int written = writeAggregates(runId, ranked, plan);
            log.info("backtest {} coarse done: {} combo(s) ranked, {} written", runId, ranked.size(), written);

            if (canceled(runId)) {
                return;
            }
            // combos_done 写真实评估数（= 落库行数），前端进度条才和 combos_total 对齐
            repository.updateProgress(runId, "REFINE", plan.coins().size(), written);
            // 参数网格存在大量「结果等价」组合：只改 layerScale、或 maxLayers 加大但层位打不满时，
            // 引擎走的是同一条交易路径（实测 648 组只有 185–192 种不同的 (IS, OOS, 成交数) 签名）。
            // 精调只取互不等价的前 topN 名，否则 Top-5 实际只回了 1 个独立结果。
            List<Ranked> distinct = distinctByResult(ranked);
            if (distinct.size() < ranked.size()) {
                log.info("backtest {} distinct results: {} of {} combos", runId, distinct.size(), ranked.size());
            }
            int refineTotal = Math.min(plan.topN(), distinct.size()) * plan.coins().size();
            repository.updateRefineTotal(runId, refineTotal);
            long bestResultId = refine(runId, plan, distinct);
            if (bestResultId > 0) {
                repository.setBestResult(runId, bestResultId);
            }
            repository.finish(runId, "DONE", null);
            log.info("backtest {} done", runId);
        } catch (RuntimeException | Error ex) {
            log.error("backtest {} failed", runId, ex);
            if (!"CANCELED".equals(repository.statusOf(runId))) {
                repository.finish(runId, "FAILED", truncate(String.valueOf(ex), 900));
            }
        }
    }

    /** 单个币的粗筛：序列只读一次，样本内/样本外各跑一遍。 */
    private void coarsePass(long runId, Plan plan, String instId, List<StrategyParams> combos, Aggregate[] totals,
            AtomicInteger coinDone, AtomicInteger untradable, AtomicInteger oosSkipped) {
        if (canceled(runId)) {
            return;
        }
        int n = combos.size();
        Aggregate[] local = new Aggregate[n];
        for (int i = 0; i < n; i++) {
            local[i] = new Aggregate();
        }
        try {
            List<PriceBar> bars = loader.load(instId, plan.bar(), plan.startMs(), plan.endMs());
            int cut = cutIndex(bars, plan.cutMs());
            List<PriceBar> inSample = bars.subList(0, cut);
            List<PriceBar> outOfSample = bars.subList(cut, bars.size());
            // 同一段的买入持有基准只算一次：策略与基准都按同一杠杆曝险比较，基准不计手续费/资金费
            double isBenchPct = priceReturnPct(inSample);
            double oosBenchPct = priceReturnPct(outOfSample);
            // 样本外样本量闸：cut 之后数据断掉的币，跑出来的只是几笔噪声成交。
            // 不合格的币不进 OOS 分母（否则「样本外收益」被 0 稀释、成交笔数比值被拉垮），
            // 同时计入 skipped，整批覆盖不足时判 INSUFFICIENT 而不是 REJECT。
            boolean oosUsable = oosSampleUsable(outOfSample.size(), inSample.size());
            if (!oosUsable) {
                oosSkipped.incrementAndGet();
            }
            // 每币只构造一次执行假设：真实资金费序列 + 合约规格（整手取整）；档位表未同步时引擎回退兜底 MMR
            CoinCtx ctx = coinCtx(instId, plan);
            EngineConfig cfg = ctx.config();
            int runnable = 0;
            for (int i = 0; i < n; i++) {
                StrategyParams params = ctx.params(combos.get(i));
                if (!ctx.fillable(params)) {
                    // 首层名义够不到最小一手：这个组合在该币上根本开不出来，不能算进样本
                    untradable.incrementAndGet();
                    continue;
                }
                runnable++;
                if (inSample.size() >= 2) {
                    local[i].addInSample(MartingaleBacktester.run(inSample, params, cfg).metrics(), plan.marginUsd(),
                            isBenchPct, params.leverage());
                }
                if (oosUsable) {
                    local[i].addOutOfSample(MartingaleBacktester.run(outOfSample, params, cfg).metrics(),
                            plan.marginUsd(), oosBenchPct, params.leverage());
                } else {
                    local[i].skipOutOfSample();
                }
            }
            if (runnable == 0) {
                log.warn("backtest coin {} untradable: 最小名义 {} > 首层名义（保证金 {} × 杠杆），该币所有组合都开不出首仓",
                        instId, ctx.minNotionalUsd(), plan.marginUsd());
            }
        } catch (RuntimeException ex) {
            log.warn("backtest coin {} skipped: {}", instId, ex.toString());
        }
        synchronized (totals) {
            for (int i = 0; i < n; i++) {
                totals[i].merge(local[i]);
            }
        }
        int done = coinDone.incrementAndGet();
        // 粗筛每跑完一个币回报一次：组数按「所有币都跑过的组」折算，
        // 上万组的大批次不会再出现「进度条一直 0、最后一次性跳到 N/N」。
        int groupsDone = (int) Math.round((double) n * done / Math.max(1, plan.coins().size()));
        repository.updateProgress(runId, "COARSE", done, Math.min(groupsDone, n));
    }

    /** 一段行情的买入持有收益率（%，首根收盘 → 末根收盘）。样本不足 2 根返回 0。 */
    /**
     * 构造单币执行上下文（A1/A3 接线）：合约规格来自 okx_min_order 快照，资金费序列来自 okx_funding_rate。
     *
     * <p>资金费：窗口内没有真实结算点时返回空列表，引擎自动回退「按 params.fundingPer8hPct 合成 8h 结算点」，
     * 结果页据此标 funding_fallback —— 不再出现"库里有真实费率却全用常量"的白跑。</p>
     */
    private CoinCtx coinCtx(String instId, Plan plan) {
        MinOrderRow row = null;
        try {
            row = minOrderRepository.findById(instId);
        } catch (RuntimeException ex) {
            log.warn("min-order lookup failed for {}: {}", instId, ex.toString());
        }
        ContractSpec contract = null;
        if (row != null && row.ctVal() != null && row.ctVal() > 0d) {
            // inverse 必须带上：币本位合约（ctValCcy=USD）一张名义恒为 ctVal 美元，
            // 按 ctVal×px 算会把 BTC-USD-SWAP 的 1 张算成 590 万美元，直接毒化 peak 与保证金。
            contract = new ContractSpec(row.ctVal(), row.lotSz() == null ? 1d : row.lotSz(),
                    row.minSz() == null ? 0d : row.minSz(), ShadowSizing.isInverse(row.ctValCcy()));
        }
        return new CoinCtx(contract, loadFundings(instId, plan.startMs(), plan.endMs()), loadTiers(instId),
                row == null ? null : row.minNotionalUsd(), plan.perCoinBudgetUsd(), plan.minLotOnly(), plan.bot(),
                plan.pxStepsMult());
    }

    /**
     * 该合约的仓位档位表（按张数升序）；未同步过档位数据时返回空列表，引擎回退 {@code DEFAULT_MMR}。
     *
     * <p>档位数据来自 OKX {@code /api/v5/public/position-tiers}，靠 {@code PositionTierService} 定时或手动
     * {@code POST /api/v1/sync/position-tiers/run} 落库。库里没有数据时不会编造档位 —— 回退值会如实体现在
     * 回放的强平价上（比真实分档更宽松，属已知乐观偏置）。</p>
     */
    private List<MarginTier> loadTiers(String instId) {
        try {
            String family = instId.endsWith("-SWAP") ? instId.substring(0, instId.length() - 5) : instId;
            List<PositionTierRepository.TierRow> rows = positionTierRepository.findByFamily(family);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<MarginTier> tiers = new ArrayList<>(rows.size());
            for (PositionTierRepository.TierRow row : rows) {
                if (row.mmr() == null || !(row.mmr() > 0d) || row.mmr() >= 1d) {
                    continue;
                }
                tiers.add(new MarginTier(row.minSz() == null ? 0d : row.minSz(),
                        row.maxSz() == null ? 0d : row.maxSz(), row.mmr()));
            }
            return tiers;
        } catch (RuntimeException ex) {
            log.warn("position-tier lookup failed for {}: {}", instId, ex.toString());
            return List.of();
        }
    }

    /** 窗口内的真实资金费结算点（升序）；异常/无数据时返回空列表，由引擎回退合成费率。 */
    private List<FundingPoint> loadFundings(String instId, long startMs, long endMs) {
        try {
            List<FundingRateRow> rows = fundingRepository.query(instId, startMs, endMs, 20_000, false);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<FundingPoint> points = new ArrayList<>(rows.size());
            for (FundingRateRow row : rows) {
                Double rate = row.realizedRate() != null ? row.realizedRate() : row.fundingRate();
                if (rate != null && row.fundingTimeMs() > 0L) {
                    points.add(new FundingPoint(row.fundingTimeMs(), rate));
                }
            }
            return points;
        } catch (RuntimeException ex) {
            log.warn("funding lookup failed for {}: {}", instId, ex.toString());
            return List.of();
        }
    }

    private static double priceReturnPct(List<PriceBar> bars) {
        if (bars == null || bars.size() < 2) {
            return 0d;
        }
        double first = bars.get(0).close();
        double last = bars.get(bars.size() - 1).close();
        if (!(first > 0d) || !(last > 0d)) {
            return 0d;
        }
        return (last / first - 1d) * 100d;
    }

    /**
     * 样本外样本量是否够用：绝对根数 + 占样本内根数的比例，两条都满足才算「这一段真的跑了」。
     *
     * <p>旧实现只看 {@code outOfSample.size() >= 2}，于是「数据在 cut 之后断掉、只剩末尾几根」
     * 的币也被当成一个完整的 OOS 样本计入分母，整批判定被个别币的噪声主导。
     * helper 拆出来是为了能单测（{@code BacktestOosCoverageTest}）。</p>
     */
    static boolean oosSampleUsable(int oosBars, int isBars) {
        if (oosBars < MIN_OOS_BARS) {
            return false;
        }
        return isBars <= 0 || oosBars >= MIN_OOS_BAR_RATIO * isBars;
    }

    /**
     * 整批的样本外覆盖率：有效 OOS 币数 / 本批币数。低于 {@link #MIN_OOS_COVERAGE_RATIO} 时，
     * 这批的样本外统计量没有代表性，判定应落到 {@code INSUFFICIENT}（数据缺口）而非 {@code REJECT}。
     */
    static boolean oosCoverageInsufficient(int oosCoins, int oosSkippedCoins, int totalCoins) {
        if (totalCoins <= 0) {
            return true;
        }
        int usable = Math.max(0, oosCoins);
        int seen = usable + Math.max(0, oosSkippedCoins);
        // 连一个币都没进 OOS 统计：没有任何样本外证据
        if (seen <= 0) {
            return true;
        }
        return (double) usable / totalCoins < MIN_OOS_COVERAGE_RATIO;
    }

    private int cutIndex(List<PriceBar> bars, long cutMs) {
        int lo = 0;
        int hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).tsMs() <= cutMs) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return Math.max(1, Math.min(lo, bars.size() - 1));
    }

    /**
     * 目标组合数：显式请求优先，其次默认抽样数，最后全网格；{@code maxCombos <= 0} 表示不设上限。
     *
     * <p>结果始终落在 {@code [1, gridSize]}：所谓"不设上限"也不会超过网格本身，而网格规模另有
     * {@code ParamRanges.DEFAULT_EXPAND_LIMIT} 的内存护栏。</p>
     */
    static int wantCombos(Integer requested, int defaultSampleSize, int maxCombos, int gridSize) {
        int grid = Math.max(1, gridSize);
        int upper = maxCombos > 0 ? Math.min(maxCombos, grid) : grid;
        int want = requested != null && requested > 0 ? requested
                : defaultSampleSize > 0 ? defaultSampleSize : grid;
        return Math.max(1, Math.min(want, upper));
    }

    private List<Ranked> rank(List<StrategyParams> combos, Aggregate[] totals, double accountCapitalUsd,
            double perCoinBudgetUsd) {
        List<Ranked> ranked = new ArrayList<>(combos.size());
        for (int i = 0; i < combos.size(); i++) {
            ranked.add(new Ranked(combos.get(i), totals[i].summary(accountCapitalUsd, perCoinBudgetUsd)));
        }
        // 排序先按「是否够格上影子」再按分数：CANDIDATE 永远排在 REJECT 前面。
        // 只按分数排会让「样本内巨亏、样本外侥幸翻正」的组合霸占 rank 1..N，
        // 页面上第一名与自动链路实际提升的那一行从此对得上。
        ranked.sort(Comparator.comparingInt((Ranked r) -> -verdictRank(r.summary().verdict()))
                .thenComparingDouble(r -> -r.summary().score())
                .thenComparingDouble(r -> -r.summary().meanOutOfSampleReturnPct()));
        return ranked;
    }

    /** 全部排名结果一次落库（不再截断）：批量 INSERT，几千行也只是几次 round-trip。 */
    private int writeAggregates(long runId, List<Ranked> ranked, Plan plan) {
        List<BacktestRepository.ResultInsert> rows = new ArrayList<>(ranked.size());
        int rank = 0;
        for (Ranked item : ranked) {
            rank++;
            Summary s = item.summary();
            // 落库参数必须是「模拟时真正用的那份」：引擎按币分摊权益（A4）跑，
            // 这里若照抄批次级总额，promote 会拿一个从未参与计算的值去配资金。
            StrategyParams stored = plan.perCoinBudgetUsd() > 0d
                    ? item.params().withAccountCapital(plan.perCoinBudgetUsd())
                    : item.params();
            rows.add(new BacktestRepository.ResultInsert(stored.key(),
                    objectMapper.writeValueAsString(stored), null, "ALL",
                    objectMapper.writeValueAsString(metricsJson(s, plan)), s.coins(), s.inSampleTrades(), s.winRate(),
                    round2(s.netPnl()), round2(s.meanInSampleReturnPct()), round2(s.meanInSampleDrawdownPct()),
                    round2(s.meanInSampleSharpe()), s.liquidations(), round2(s.meanOutOfSampleReturnPct()),
                    s.verdict(), rank));
        }
        repository.insertResults(runId, rows);
        return rows.size();
    }

    private Map<String, Object> metricsJson(Summary s, Plan plan) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("score", round2(s.score()));
        metrics.put("coinWinRatePct", round2(s.coinWinRatePct()));
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("returnPct", round2(s.meanInSampleReturnPct()));
        in.put("maxDrawdownPct", round2(s.meanInSampleDrawdownPct()));
        in.put("trades", s.inSampleTrades());
        in.put("sharpe", round2(s.meanInSampleSharpe()));
        metrics.put("inSample", in);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("returnPct", round2(s.meanOutOfSampleReturnPct()));
        out.put("maxDrawdownPct", round2(s.meanOutOfSampleDrawdownPct()));
        out.put("trades", s.outOfSampleTrades());
        metrics.put("outOfSample", out);
        metrics.put("coins", s.coins());
        metrics.put("oosCoins", s.oosCoins());
        metrics.put("oosCoinsSkipped", s.oosSkippedCoins());
        metrics.put("oosBarsMin", MIN_OOS_BARS);
        // 基准：同窗口买入持有（按该组合杠杆放大，不计手续费/资金费）。
        // 只有 excess（策略 − 基准）为正，才说明这套马丁不是在单纯吃行情 beta。
        Map<String, Object> bench = new LinkedHashMap<>();
        bench.put("inSampleBuyHoldPct", round2(s.meanInSampleBenchmarkPct()));
        bench.put("outOfSampleBuyHoldPct", round2(s.meanOutOfSampleBenchmarkPct()));
        bench.put("inSampleExcessPct", round2(s.meanInSampleExcessPct()));
        bench.put("outOfSampleExcessPct", round2(s.meanOutOfSampleExcessPct()));
        bench.put("inSampleCapitalReturnPct", round2(s.meanInSampleCapitalReturnPct()));
        bench.put("outOfSampleCapitalReturnPct", round2(s.meanOutOfSampleCapitalReturnPct()));
        metrics.put("benchmark", bench);
        metrics.put("excessPct", round2(s.meanOutOfSampleExcessPct()));
        // 共享账户：各币峰值保证金之和 vs 账户权益 × 95%（同时满仓的上界，保守）
        Map<String, Object> portfolio = new LinkedHashMap<>();
        portfolio.put("peakMarginUsd", round2(s.portfolioPeakMarginUsd()));
        // 两个口径都要留在证据里：账户总额 = 判定闸门的分母；每币预算 = 引擎 allowsLayer 的入参
        portfolio.put("accountCapitalUsd", round2(plan.accountCapitalUsd()));
        portfolio.put("perCoinBudgetUsd", round2(plan.perCoinBudgetUsd()));
        portfolio.put("note", "各币峰值已用保证金之和（同时满仓上界），需 <= 账户权益 × 95% 才够格上影子；"
                + "每币预算 = 账户权益 / 币数，是单币加仓闸门的分母；"
                + "oosCoinsSkipped = cut 之后数据不足 " + MIN_OOS_BARS + " 根、被排除在样本外统计外的币数");
        metrics.put("portfolio", portfolio);
        metrics.put("scoreFormula", "score = 1.0*min(OOSreturn,50) + 0.3*OOSexcess - 0.5*OOSdd"
                + " - 2.0*min(liq,5) + 0.3*min(ISreturn,50)");
        metrics.put("verdictRule",
                "CANDIDATE = 硬闸（IS 成交 ≥ " + MIN_TRADES + "、OOS 成交 ≥ " + MIN_OOS_TRADES
                        + " 且 ≥ IS 成交 × " + MIN_OOS_TRADE_RATIO
                        + "、OOS 段数据 ≥ " + MIN_OOS_BARS + " 根且 ≥ IS 根数 × " + MIN_OOS_BAR_RATIO
                        + "、OOS 回撤 < " + (int) MAX_OOS_DRAWDOWN_PCT + "%、IS 回撤 < "
                        + (int) MAX_IS_DRAWDOWN_PCT + "%、强平 ≤ max(1, min(5, 覆盖币数 × "
                        + MAX_LIQUIDATIONS_PER_COIN + "))、组合峰值保证金 ≤ 账户权益 × 95%）"
                        + " 且 (两段收益均为正 | （样本内为正、跑赢买入持有且 OOS 收益 > -10%）)"
                        + " 且 每币预算收益 / 样本内最大回撤 >= " + MIN_IN_SAMPLE_CALMAR
                        + "；OOS 有效币数 / 币数 < " + MIN_OOS_COVERAGE_RATIO + " 时整批判 INSUFFICIENT（数据缺口，不是策略不合格）");
        // 资金口径：同一个 netPnl 除以不同分母，答案差一个量级。两个都留在证据里，前端各占一格。
        Map<String, Object> returns = new LinkedHashMap<>();
        returns.put("onPeakMarginPct", round2(s.returnOnPeakMarginPct()));
        returns.put("onPerCoinBudgetPct", round2(s.returnOnBudgetPct()));
        returns.put("note", "onPeakMarginPct = 净盈亏 / 各币峰值保证金之和（同时满仓口径）；"
                + "onPerCoinBudgetPct = 净盈亏 / 每币预算（现行资金分配口径）");
        metrics.put("returnOn", returns);
        return metrics;
    }

    /** 精调：Top-N 组合逐币跑全区间落明细；冠军额外落逐笔成交与资金曲线。返回冠军聚合行 id（无则 0）。 */
    private long refine(long runId, Plan plan, List<Ranked> ranked) {
        int topCount = Math.min(plan.topN(), ranked.size());
        long bestResultId = 0;
        int refineDone = 0;
        int refineTotal = 0;
        for (Ranked item : ranked.subList(0, topCount)) {
            if (canceled(runId)) {
                return bestResultId;
            }
            boolean champion = item == ranked.get(0);
            if (champion) {
                bestResultId = aggregateId(runId, item.params().key());
            }
            for (String instId : plan.coins()) {
                // 精调是一个组合×逐币的循环，按币写进度：否则 REFINE 阶段进度条会一直停在上一步的 100%。
                refineTotal = Math.max(refineTotal, topCount * plan.coins().size());
                repository.updateRefineProgress(runId, refineDone, refineTotal);
                CoinCtx ctx = coinCtx(instId, plan);
                StrategyParams params = ctx.params(item.params());
                if (!ctx.fillable(params)) {
                    continue;
                }
                List<PriceBar> bars = loader.load(instId, plan.bar(), plan.startMs(), plan.endMs());
                if (bars.size() < 2) {
                    continue;
                }
                BacktestOutcome out = MartingaleBacktester.run(bars, params, ctx.config());
                BacktestMetrics m = out.metrics();
                long resultId = repository.insertResult(runId, new BacktestRepository.ResultInsert(
                        params.key(), objectMapper.writeValueAsString(params), instId, "COIN",
                        objectMapper.writeValueAsString(Map.of("metrics", m)), 1, m.trades(), m.winRate(),
                        // net_pnl 是美元列：直接用引擎的已实现盈亏，不再用 returnPct 反推
                        // （F6 之后 returnPct 的分母是峰值已用保证金，反推会随层数失真）。
                        round2(m.netPnlUsd()), round2(m.returnPct()),
                        round2(m.maxDrawdownPct()),
                        round2(m.sharpe()), m.liquidations(), null, "COIN", null));
                if (champion) {
                    repository.insertTrades(runId, resultId, instId, out.trades());
                    repository.insertEquity(resultId, out.equity());
                }
                refineDone++;
                repository.updateRefineProgress(runId, refineDone, refineTotal);
            }
        }
        repository.updateRefineProgress(runId, refineTotal, refineTotal);
        return bestResultId;
    }

    /**
     * 按「回测结果签名」去重并保持排名顺序：签名 = 样本内收益 / 样本外收益 / 成交数 / 强平次数（两位小数）。
     *
     * <p>只保留每组等价参数中排名最靠前的那个，避免精调把 Top-N 全部花在同一条交易路径上。</p>
     */
    private static List<Ranked> distinctByResult(List<Ranked> ranked) {
        Map<String, Ranked> seen = new LinkedHashMap<>();
        for (Ranked item : ranked) {
            Summary s = item.summary();
            String signature = round2(s.meanInSampleReturnPct()) + "|" + round2(s.meanOutOfSampleReturnPct())
                    + "|" + s.inSampleTrades() + "|" + s.outOfSampleTrades() + "|" + s.liquidations();
            seen.putIfAbsent(signature, item);
        }
        return List.copyOf(seen.values());
    }

    private long aggregateId(long runId, String paramKey) {
        return repository.findResultIdByParamKey(runId, paramKey);
    }

    // ------------------------------------------------------------------ 查询

    public Map<String, Object> runs(int limit, int offset) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", repository.countRuns());
        body.put("limit", limit);
        body.put("offset", offset);
        body.put("items", repository.listRuns(limit, offset));
        return body;
    }

    public Map<String, Object> detail(long runId) {
        BacktestRunRow run = repository.findRun(runId);
        if (run == null) {
            throw new NotFoundException("backtest run not found: " + runId);
        }
        List<BacktestResultRow> results = repository.listResults(runId, 50);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("run", run);
        body.put("results", results);
        body.put("resultTotal", repository.countResults(runId));
        BacktestResultRow best = null;
        if (run.bestResultId() != null) {
            best = repository.findResult(run.bestResultId());
        }
        body.put("best", best);
        return body;
    }

    public List<BacktestResultRow> results(long runId, int limit) {
        requireRun(runId);
        return repository.listResults(runId, limit);
    }

    public List<BacktestResultRow> coinResults(long runId, long resultId, int limit) {
        requireRun(runId);
        BacktestResultRow row = repository.findResult(resultId);
        if (row == null || row.runId() != runId) {
            throw new NotFoundException("backtest result not found: " + resultId);
        }
        return repository.listCoinResultsByKey(runId, row.paramKey(), limit);
    }

    public List<Map<String, Object>> trades(long runId, Long resultId, int limit) {
        requireRun(runId);
        if (resultId == null) {
            return repository.listTrades(runId, null, limit);
        }
        BacktestResultRow row = repository.findResult(resultId);
        if (row == null || row.runId() != runId) {
            throw new NotFoundException("backtest result not found: " + resultId);
        }
        // 聚合行（segment=ALL）没有自己的成交明细，明细挂在该组合的逐币行上，按 param_key 汇总返回
        if ("ALL".equals(row.segment())) {
            return repository.listTradesByParamKey(runId, row.paramKey(), limit);
        }
        return repository.listTrades(runId, resultId, limit);
    }

    /**
     * 资金曲线。只落冠军组合的逐币行（segment=COIN），聚合行天然没有曲线（返回空列表）。
     *
     * <p>必须带 runId 做归属校验：早期版本只按 resultId 查，跨批次也能读到别人的曲线。</p>
     */
    public List<Map<String, Object>> equity(long runId, long resultId, int limit) {
        requireRun(runId);
        BacktestResultRow row = repository.findResult(resultId);
        if (row == null || row.runId() != runId) {
            throw new NotFoundException("backtest result not found: " + resultId);
        }
        return repository.listEquity(resultId, limit);
    }

    public Map<String, Object> cancel(long runId) {
        requireRun(runId);
        boolean changed = repository.markCanceled(runId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("canceled", changed);
        body.put("status", repository.statusOf(runId));
        return body;
    }

    /** 把某个聚合结果提升为候选策略（写入 okx_strategy，status=CANDIDATE，mode 固定 SHADOW）。 */
    public Map<String, Object> promote(long runId, Long resultId, String name, String note) {
        BacktestRunRow run = repository.findRun(runId);
        if (run == null) {
            throw new NotFoundException("backtest run not found: " + runId);
        }
        BacktestResultRow target;
        if (resultId != null) {
            target = repository.findResult(resultId);
            if (target == null || target.runId() != runId) {
                throw new NotFoundException("backtest result not found: " + resultId);
            }
        } else if (run.bestResultId() != null) {
            target = repository.findResult(run.bestResultId());
        } else {
            target = repository.listResults(runId, 1).stream().findFirst().orElse(null);
        }
        if (target == null) {
            throw new NotFoundException("no backtest result to promote in run " + runId);
        }
        if (!"ALL".equals(target.segment())) {
            throw new BadRequestException("only aggregate results (segment=ALL) can be promoted");
        }
        // 判定放宽到 profitable || beatsHold 之后，候选池里会混进「带超额但回撤偏大」的组合。
        // 提升是往实盘走的最后一步，这里必须比判定更严：OOS 回撤超过 15% 的一律不提升。
        double oosDrawdown = oosDrawdownOf(target);
        if (Double.isFinite(oosDrawdown) && oosDrawdown >= PROMOTE_MAX_OOS_DRAWDOWN_PCT) {
            throw new BadRequestException("OOS 回撤 " + round2(oosDrawdown) + "% 超过提升上限 "
                    + (int) PROMOTE_MAX_OOS_DRAWDOWN_PCT + "%，该结果只能作为观察样本");
        }
        String strategyName = name == null || name.isBlank()
                ? "bt-" + runId + "-" + Integer.toHexString(target.paramKey().hashCode())
                : name.trim();
        double margin = 100d;
        double accountCapital = 0d;
        try {
            JsonNode params = objectMapper.readTree(target.params());
            JsonNode m = params == null ? null : params.get("initialMarginUsd");
            if (m != null && m.isNumber()) {
                margin = m.asDouble();
            }
            JsonNode c = params == null ? null : params.get("accountCapitalUsd");
            if (c != null && c.isNumber()) {
                accountCapital = c.asDouble();
            }
        } catch (RuntimeException ex) {
            log.warn("params json of result {} unreadable: {}", target.id(), ex.toString());
        }
        if (!(accountCapital > 0d)) {
            accountCapital = margin;
        }
        // 账户权益必须覆盖回测里真正用掉的峰值保证金：否则加仓闸门会把回测开过的层全部禁掉，
        // 推荐出来的参数在影子里一层也加不动（"回测 8 层 / 影子 1 层"的对不上）。
        // 闸门只放行到权益的 95%，所以峰值要除以 LAYER_HEADROOM 才能真的重新占用到那个水位
        // （新批次自带的 accountCapitalUsd 已满足该不等式，这里只对旧批次结果起作用）。
        double peak = recommendedCapital(run, target, 0d);
        double recommended = Math.max(accountCapital,
                peak > 0d ? round2(peak / ShadowMath.LAYER_HEADROOM) : 0d);
        if (recommended > accountCapital) {
            log.info("promote result {}: accountCapitalUsd {} -> {} (peak margin of backtest)", target.id(),
                    accountCapital, recommended);
            accountCapital = recommended;
        }
        String universe = objectMapper.writeValueAsString(Map.of("instIds", coinsOf(run)));
        // 列与参数必须一致：capitalPerCoinUsd 表示"这一币能动用的账户权益"，写进 params.accountCapitalUsd；
        // initialMarginUsd 是每笔首层预算，保持回测时的值不动（改了首层名义就和回测脱节）。
        String paramsJson = target.params();
        if (accountCapital > 0d) {
            try {
                ObjectNode node = (ObjectNode) objectMapper.readTree(paramsJson);
                node.put("accountCapitalUsd", accountCapital);
                paramsJson = objectMapper.writeValueAsString(node);
            } catch (RuntimeException ex) {
                log.warn("params json of result {} not rewritable: {}", target.id(), ex.toString());
            }
        }
        long strategyId = repository.promoteStrategy(strategyName, paramsJson, universe, accountCapital, runId,
                note == null || note.isBlank() ? "promoted from backtest run " + runId : note);
        return repository.findStrategy(strategyId);
    }

    /**
     * 聚合行的样本外回撤（%）：从 metrics jsonb 的 {@code outOfSample.maxDrawdownPct} 读；读不到返回 NaN
     * （旧批次没有该字段时不做提升闸，保持向后兼容）。
     */
    private double oosDrawdownOf(BacktestResultRow target) {
        try {
            JsonNode metrics = objectMapper.readTree(target.metrics());
            JsonNode node = metrics == null ? null : metrics.get("outOfSample");
            JsonNode dd = node == null ? null : node.get("maxDrawdownPct");
            return dd != null && dd.isNumber() ? dd.asDouble() : Double.NaN;
        } catch (RuntimeException ex) {
            log.warn("metrics json of result {} unreadable: {}", target.id(), ex.toString());
            return Double.NaN;
        }
    }

    /**
     * 回测里该组合逐币的峰值已用保证金（F6：{@code returnPct = netPnl / peakMarginUsed}），取各币最大值。
     *
     * <p>逐币行同时存了 {@code net_pnl} 与 {@code net_pnl_pct}，反算即可拿到当时的峰值占用，
     * 不必把 90 天 1m 序列重新读一遍。反算不到（收益为负）时返回 {@code fallback}。</p>
     */
    private double recommendedCapital(BacktestRunRow run, BacktestResultRow target, double fallback) {
        try {
            List<BacktestResultRow> coins = repository.listCoinResultsByKey(run.id(), target.paramKey(), CAPITAL_SAMPLE_COINS);
            double peak = 0d;
            for (BacktestResultRow coin : coins) {
                Double pnl = coin.netPnl();
                Double pct = coin.netPnlPct();
                if (pnl == null || pct == null || pnl <= 0d || pct <= 0d) {
                    continue;
                }
                peak = Math.max(peak, pnl / pct * 100d);
            }
            return peak > 0d ? round2(peak) : fallback;
        } catch (RuntimeException ex) {
            log.warn("peak margin of result {} unreadable: {}", target.id(), ex.toString());
            return fallback;
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> coinsOf(BacktestRunRow run) {
        if (run.request() == null || run.request().isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = objectMapper.readTree(run.request());
            JsonNode ids = node == null ? null : node.get("instIds");
            if (ids != null && ids.isArray()) {
                List<String> out = new ArrayList<>();
                ids.forEach(item -> out.add(item.asString()));
                return out;
            }
        } catch (RuntimeException ex) {
            log.warn("request json of run {} unreadable: {}", run.id(), ex.toString());
        }
        return List.of();
    }

    private void requireRun(long runId) {
        if (repository.findRun(runId) == null) {
            throw new NotFoundException("backtest run not found: " + runId);
        }
    }

    private boolean canceled(long runId) {
        return "CANCELED".equals(repository.statusOf(runId));
    }

    // ---------------------------------------------------------------- 值类型

    private record Plan(String bar, long startMs, long endMs, long cutMs, double marginUsd, double accountCapitalUsd,
            double perCoinBudgetUsd, int topN, List<String> coins, List<StrategyParams> combos,
            Map<String, Object> request, String label, Long strategyId, boolean minLotOnly, BotMode bot,
            double pxStepsMult) {
    }

    /**
     * 单币回放上下文：合约规格（按整手取整）、真实资金费序列、档位表（可空）、最小名义（可开性预检）、
     * 该币分到的权益预算。
     */
    private record CoinCtx(ContractSpec contract, List<FundingPoint> fundings, List<MarginTier> tiers,
            Double minNotionalUsd, double budgetUsd, boolean minLotOnly, BotMode bot, double pxStepsMult) {

        /**
         * 该币的回放配置。机器人形态（{@link BotMode#CONTRACT_DCA}）走
         * {@link LayerStepMode#BOT_LADDER}，与影子引擎和真实 contract_dca 机器人的加仓层位同口径。
         */
        EngineConfig config() {
            EngineConfig cfg = EngineConfig.standard().withContract(contract).withFundings(fundings)
                    .withMinLotOnly(minLotOnly)
                    .withLayerStepMode(bot.layerStepMode())
                    .withPxStepsMult(pxStepsMult);
            return tiers.isEmpty() ? cfg : cfg.withMarginTiers(tiers);
        }

        StrategyParams params(StrategyParams base) {
            return base.withAccountCapital(budgetUsd);
        }

        /** 首层名义（保证金 × 杠杆）都够不到平台最小名义时，这个组合在该币上根本开不出首仓。 */
        boolean fillable(StrategyParams params) {
            // 最小张数口径下张数写死为 minSz，与「保证金 × 杠杆」无关，可开性预检不再适用。
            if (minLotOnly) {
                return true;
            }
            if (minNotionalUsd == null || !(minNotionalUsd > 0d)) {
                return true;
            }
            return params.initialMarginUsd() * params.leverage() >= minNotionalUsd;
        }
    }

    /** 跨币聚合（样本内 + 样本外）。 */
    private static final class Aggregate {

        double isReturnSum;
        double isDrawdownSum;
        double isSharpeSum;
        double isPnlSum;
        double oosReturnSum;
        double oosDrawdownSum;
        double oosPnlSum;
        int isTrades;
        int oosTrades;
        int isWins;
        int coins;
        int oosCoins;
        /** 样本外数据不足、被排除在 OOS 统计外的币数（不进分母，但要暴露出来）。 */
        int oosSkippedCoins;
        int liquidations;
        /** 按「初始保证金」口径的收益率（与买入持有基准同分母）。 */
        double isCapitalSum;
        double oosCapitalSum;
        /** 同期买入持有收益（已按该组合杠杆放大，近似同曝险）%。 */
        double isBenchSum;
        double oosBenchSum;
        /**
         * 各币**峰值已用保证金**之和（样本内）：这是"同时满仓"的上界，用来回答
         * "这套参数在共享账户里到底开不开得出来"。旧版每个币各算各的权益，加起来才暴露超配。
         */
        double isPeakMarginSum;

        void addInSample(BacktestMetrics m, double margin, double priceReturnPct, double leverage) {
            if (m.trades() <= 0) {
                return;
            }
            coins++;
            isTrades += m.trades();
            isWins += (int) Math.round(m.winRate() * m.trades() / 100d);
            isReturnSum += m.returnPct();
            isDrawdownSum += m.maxDrawdownPct();
            isSharpeSum += m.sharpe();
            isPnlSum += m.netPnlUsd();
            liquidations += m.liquidations();
            isCapitalSum += margin <= 0d ? 0d : m.netPnlUsd() / margin * 100d;
            isBenchSum += priceReturnPct * leverage;
            isPeakMarginSum += peakMarginOf(m);
        }

        void addOutOfSample(BacktestMetrics m, double margin, double priceReturnPct, double leverage) {
            // OOS 样本数必须独立统计（F9）：只有 IS 有成交的币不能当 OOS 的分母，
            // 否则"OOS 正收益"只是"少数 OOS 有成交的币"的均值，系统性高估。
            oosCoins++;
            oosTrades += m.trades();
            oosReturnSum += m.returnPct();
            oosDrawdownSum += m.maxDrawdownPct();
            oosPnlSum += m.netPnlUsd();
            oosCapitalSum += margin <= 0d ? 0d : m.netPnlUsd() / margin * 100d;
            oosBenchSum += priceReturnPct * leverage;
        }

        /** 该币样本外数据不足：不进 OOS 分母，只记一笔「被跳过」，供整批覆盖率判据使用。 */
        void skipOutOfSample() {
            oosSkippedCoins++;
        }

        void merge(Aggregate other) {
            isReturnSum += other.isReturnSum;
            isDrawdownSum += other.isDrawdownSum;
            isSharpeSum += other.isSharpeSum;
            isPnlSum += other.isPnlSum;
            oosReturnSum += other.oosReturnSum;
            oosDrawdownSum += other.oosDrawdownSum;
            oosPnlSum += other.oosPnlSum;
            isTrades += other.isTrades;
            oosTrades += other.oosTrades;
            oosCoins += other.oosCoins;
            oosSkippedCoins += other.oosSkippedCoins;
            isWins += other.isWins;
            coins += other.coins;
            liquidations += other.liquidations;
            isCapitalSum += other.isCapitalSum;
            oosCapitalSum += other.oosCapitalSum;
            isBenchSum += other.isBenchSum;
            oosBenchSum += other.oosBenchSum;
            isPeakMarginSum += other.isPeakMarginSum;
        }

        /**
         * 该币的峰值已用保证金：直接用引擎回传的 {@link BacktestMetrics#peakMarginUsd()}。
         *
         * <p>旧实现用「净盈亏 / 收益率」反推，收益率接近 0 时分母被噪声放大，反推出比整个账户还大的
         * 保证金（本批出现过 83 万 U 对 41.5 万 U 的门限），PEAK 判据因此失真。</p>
         */
        private static double peakMarginOf(BacktestMetrics m) {
            double peak = m.peakMarginUsd();
            return peak > 0d && Double.isFinite(peak) ? peak : 0d;
        }

        Summary summary(double accountCapitalUsd, double perCoinBudgetUsd) {
            double isReturn = coins == 0 ? 0d : isReturnSum / coins;
            double isDrawdown = coins == 0 ? 0d : isDrawdownSum / coins;
            // F9：OOS 用自己样本数做分母；用 IS 的 coins 会把"没有 OOS 成交的币"当成 0 收益混进来以外的
            // 相反问题——只有 IS 有成交的币计入分母，少数 OOS 有成交的币被放大。
            double oosReturn = oosCoins == 0 ? 0d : oosReturnSum / oosCoins;
            double oosDrawdown = oosCoins == 0 ? 0d : oosDrawdownSum / oosCoins;
            double winRate = isTrades == 0 ? 0d : isWins * 100d / isTrades;
            // 收益全部按「初始保证金」口径与买入持有基准比较：原来 returnPct 的分母是峰值已用保证金，
            // 层数越多分母越大，基准又不存在，于是"杠杆堆出来的一条单边行情"总能拿最高分。
            double isCapital = coins == 0 ? 0d : isCapitalSum / coins;
            double isBench = coins == 0 ? 0d : isBenchSum / coins;
            double oosCapital = oosCoins == 0 ? 0d : oosCapitalSum / oosCoins;
            double oosBench = oosCoins == 0 ? 0d : oosBenchSum / oosCoins;
            double isExcess = isCapital - isBench;
            double oosExcess = oosCapital - oosBench;
            double score = scoreOf(oosReturn, oosExcess, oosDrawdown, liquidations, isReturn);
            // Calmar 的分子分母必须同源：回撤分母是该币分到的预算，收益也得用同一份预算折算，
            // 否则「层数越少越容易过闸」。perCoinBudget 未给时退回逐币 returnPct（= 单币口径，等价）。
            double isBudgetReturn = perCoinBudgetUsd > 0d && coins > 0
                    ? isPnlSum / coins / perCoinBudgetUsd * 100d
                    : isReturn;
            String verdict = verdictFor(isTrades, isReturn, oosReturn, oosTrades, oosDrawdown, liquidations,
                    isDrawdown, oosExcess, isPeakMarginSum, accountCapitalUsd, coins, isBudgetReturn);
            // 样本外覆盖不足 → INSUFFICIENT（数据缺口），不是 REJECT（策略不合格）：
            // 数据补回来重跑可能是 CANDIDATE，判成 REJECT 会让人误以为这套参数被否掉了。
            // 只在判定不是 CANDIDATE 时改写，避免覆盖不足反而挡住真正的候选。
            if (!"CANDIDATE".equals(verdict) && oosCoverageInsufficient(oosCoins, oosSkippedCoins, coins)) {
                verdict = "INSUFFICIENT";
            }
            // 两个资金口径必须分开：峰值已用保证金回答「同时满仓要多大账户」，每币预算回答
            // 「按现行分配能不能开出来」；混成一个数会让小账户看到虚高的「收益率」。
            double returnOnPeakMargin = isPeakMarginSum > 0d ? isPnlSum / isPeakMarginSum * 100d : 0d;
            double returnOnBudget = perCoinBudgetUsd > 0d ? isPnlSum / perCoinBudgetUsd * 100d : 0d;
            return new Summary(score, isReturn, isDrawdown, coins == 0 ? 0d : isSharpeSum / coins, winRate,
                    isPnlSum, isTrades, oosTrades, oosReturn, oosDrawdown, liquidations, coins, oosCoins,
                    oosSkippedCoins, verdict,
                    isCapital, oosCapital, isBench, oosBench, isExcess, oosExcess, isPeakMarginSum,
                    returnOnPeakMargin, returnOnBudget);
        }
    }

    /**
     * CANDIDATE 判定（可单测的纯函数）。
     *
     * <p>六条件同时成立才够格进影子（方案 §2.7 + 基准 / IS 回撤两道闸门）：只看收益正负，
     * 会把"凑巧翻正"或"单纯吃到单边行情 beta"的组合推上实盘。</p>
     */
    static String verdictFor(int isTrades, double isReturn, double oosReturn, int oosTrades, double oosDrawdown,
            int liquidations, double isDrawdown, double oosExcess) {
        return verdictFor(isTrades, isReturn, oosReturn, oosTrades, oosDrawdown, liquidations, isDrawdown, oosExcess,
                0d, 0d);
    }

    /**
     * 带共享账户约束的判定：{@code portfolioPeakMarginUsd} 是各币峰值已用保证金之和（同时满仓的上界），
     * 必须落在 {@code accountCapitalUsd × 95%} 以内——否则这套参数在真实账户里根本开不出来，
     * 收益再漂亮也只是纸上仓位。{@code accountCapitalUsd <= 0} 视为未给约束（保持旧行为）。
     */
    static String verdictFor(int isTrades, double isReturn, double oosReturn, int oosTrades, double oosDrawdown,
            int liquidations, double isDrawdown, double oosExcess, double portfolioPeakMarginUsd,
            double accountCapitalUsd) {
        return verdictFor(isTrades, isReturn, oosReturn, oosTrades, oosDrawdown, liquidations, isDrawdown, oosExcess,
                portfolioPeakMarginUsd, accountCapitalUsd, 0);
    }

    /**
     * 带「覆盖币数」的判定：强平闸门按币数放宽到 {@link #allowedLiquidations(int)} 次。
     *
     * <p>{@code coins <= 0} 视为未给覆盖信息，保持「强平必须为 0」的旧口径（单测与旧调用点不变）。</p>
     */
    static String verdictFor(int isTrades, double isReturn, double oosReturn, int oosTrades, double oosDrawdown,
            int liquidations, double isDrawdown, double oosExcess, double portfolioPeakMarginUsd,
            double accountCapitalUsd, int coins) {
        return verdictFor(isTrades, isReturn, oosReturn, oosTrades, oosDrawdown, liquidations, isDrawdown,
                oosExcess, portfolioPeakMarginUsd, accountCapitalUsd, coins, isReturn);
    }

    /**
     * 完整判定：{@code isBudgetReturn} 是样本内「每币预算口径」收益率（净盈亏 / 币数 / 每币预算）。
     *
     * <p>Calmar 要求分子分母同源：{@code isDrawdown} 的分母是该币分到的预算（引擎 addPoint 从 capital
     * 起算），而逐币 {@code returnPct} 的分母是峰值已用保证金。混用会让「层数少、名义小」的组合
     * 凭空过得更容易——实测 120 币批次 IS 收益 / IS 回撤 的中位数在混口径下是 −2.13，换成预算口径是 −0.71。
     * 单币回放且预算 = 首层保证金时两个口径等价，所以旧调用点直接传 {@code isReturn} 即可。</p>
     */
    static String verdictFor(int isTrades, double isReturn, double oosReturn, int oosTrades, double oosDrawdown,
            int liquidations, double isDrawdown, double oosExcess, double portfolioPeakMarginUsd,
            double accountCapitalUsd, int coins, double isBudgetReturn) {
        if (isTrades < MIN_TRADES) {
            return "INSUFFICIENT";
        }
        boolean fitsAccount = !(accountCapitalUsd > 0d)
                || ShadowMath.allowsLayer(accountCapitalUsd, 0d, 0d, portfolioPeakMarginUsd);
        // 过硬闸：数据量、强平、两段回撤、共享账户容量。任一不满足，收益再高也不进候选。
        boolean capitalSafe = oosDrawdown < MAX_OOS_DRAWDOWN_PCT && isDrawdown < MAX_IS_DRAWDOWN_PCT
                && liquidations <= allowedLiquidations(coins) && fitsAccount;
        // 样本量下限：绝对笔数之外还要看「样本外是否真的跑起来了」（见 MIN_OOS_TRADE_RATIO）。
        // 样本内没成交（isTrades<=0）时比值无意义，交给 MIN_TRADES 那条闸处理。
        boolean enoughData = oosTrades >= MIN_OOS_TRADES
                && (isTrades <= 0 || oosTrades >= MIN_OOS_TRADE_RATIO * isTrades);
        // 软闸：要么两段都是真赚，要么跑赢同期买入持有且 OOS 亏损不超过 10%。
        // 旧规则只认 profitable，整批 4000 组里没有一个两段都为正的组合，于是连续 6 天零候选——
        // 判定变成了「宁缺毋滥」的开关而不是筛子。加 beatsHold 分支把「跑赢 beta 的小幅回撤」
        // 也纳入候选池（-10% 地板防止把亏损包装成超额）。
        boolean profitable = isReturn > 0d && oosReturn > 0d;
        // beatsHold 同时要求样本内为正，不能只要求「没崩」。实测走这条分支的候选平均样本内
        // −3.94%（run 952，26 条）/ −1.17%（run 953，3 条）/ −4.31%（run 946 全域重放，81 条），
        // 它们只是跑赢了同样在跌的买入持有基准，却被排进 rank 7..10。收紧后 946 候选 122 → 51、
        // 952 101 → 76、953 6 → 3，且全部候选样本内为正（平均从 −1.73% 抬到 +3.41%）。
        boolean beatsHold = oosExcess > 0d && oosReturn > -10d && isReturn > 0d;
        // 风险调整闸：收益必须至少是样本内最大回撤的 {@link #MIN_IN_SAMPLE_CALMAR} 倍。
        // 没有回撤（<=0）时视为通过——分母为 0 不代表风险无限。
        boolean riskAdjusted = isDrawdown <= 0d || isBudgetReturn / isDrawdown >= MIN_IN_SAMPLE_CALMAR;
        if (capitalSafe && enoughData && (profitable || beatsHold) && riskAdjusted) {
            return "CANDIDATE";
        }
        return "REJECT";
    }

    /**
     * 排序分（可单测的纯函数）：样本外绝对收益是主项，超额只做同分 tiebreak，强平按次重罚。
     *
     * <p>OOS 收益封顶 50%：小币极值（实测 UP +772%、2Z +745%）会把排名整体带偏；强平封顶 5 次是因为
     * 一次以上强平已经是结构性缺陷，第 6 次的边际惩罚没有信息量。</p>
     */
    static double scoreOf(double oosReturn, double oosExcess, double oosDrawdown, int liquidations) {
        return scoreOf(oosReturn, oosExcess, oosDrawdown, liquidations, Double.NaN);
    }

    /**
     * 排序分（含样本内收益项）：{@code isReturn} 为 NaN 时不参与（保持四参调用的旧行为）。
     *
     * <p>加 IS 项的原因是「排序与判定脱钩」：旧分只看 OOS，实测 run 948 里样本内 −154%、
     * 强平 5 次、样本外 +39.87% 的组合拿到 82.43 分，把 rank 1..12 全占满，
     * 而真正够格上影子的 CANDIDATE 排到了第 68 名以后——排行榜第一名是个必亏参数。</p>
     */
    static double scoreOf(double oosReturn, double oosExcess, double oosDrawdown, int liquidations, double isReturn) {
        double cappedReturn = Math.max(-100d, Math.min(oosReturn, 50d));
        double score = cappedReturn + 0.3d * oosExcess - 0.5d * oosDrawdown - 2.0d * Math.min(liquidations, 5);
        if (Double.isFinite(isReturn)) {
            score += 0.3d * Math.max(-100d, Math.min(isReturn, 50d));
        }
        return score;
    }

    /**
     * 允许的强平次数：{@code coins <= 0} → 0（沿用「零容忍」口径），否则 {@code clamp(coins × 0.05, 1, 5)}。
     */
    static int allowedLiquidations(int coins) {
        if (coins <= 0) {
            return 0;
        }
        return Math.max(1, Math.min(5, (int) Math.floor(coins * MAX_LIQUIDATIONS_PER_COIN)));
    }

    private record Summary(double score, double meanInSampleReturnPct, double meanInSampleDrawdownPct,
            double meanInSampleSharpe, double winRate, double netPnl, int inSampleTrades, int outOfSampleTrades,
            double meanOutOfSampleReturnPct, double meanOutOfSampleDrawdownPct, int liquidations, int coins,
            int oosCoins, int oosSkippedCoins, String verdict, double meanInSampleCapitalReturnPct,
            double meanOutOfSampleCapitalReturnPct,
            double meanInSampleBenchmarkPct, double meanOutOfSampleBenchmarkPct, double meanInSampleExcessPct,
            double meanOutOfSampleExcessPct, double portfolioPeakMarginUsd, double returnOnPeakMarginPct,
            double returnOnBudgetPct) {

        double coinWinRatePct() {
            return winRate;
        }
    }

    private record Ranked(StrategyParams params, Summary summary) {
    }

    /** 排序分组：CANDIDATE 最高、REJECT 其次、INSUFFICIENT 垫底（数据不足的不该压过被判过的）。 */
    static int verdictRank(String verdict) {
        if (verdict == null) {
            return 0;
        }
        return switch (verdict) {
            case "CANDIDATE" -> 3;
            case "REJECT" -> 2;
            case "INSUFFICIENT" -> 1;
            default -> 0;
        };
    }

    // ---------------------------------------------------------------- 工具

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round2(double value) {
        if (!Double.isFinite(value)) {
            return 0d;
        }
        return Math.round(value * 100d) / 100d;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
