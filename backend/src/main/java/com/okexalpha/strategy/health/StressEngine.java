package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;

/**
 * 马丁机器人（contract_dca）的压力投影引擎。
 *
 * <p>回答的是投资者真正会问的那句话：「价格再跌多少，我这台机器人会先被强平？」
 * 而不是「现在离强平几个点」。两者差别巨大：马丁在下跌途中会不断加仓，
 * 平均成本一路下移、仓位一路变大，强平价是<b>随着成交推进而移动的目标</b>，
 * 静态地看当前持仓的强平距离会系统性高估安全性。</p>
 *
 * <p>因此这里做的是「逐层推进的动力学」：给定一个价格水平，先算出到该水平为止
 * 已经成交了哪几层，再由这些层算出新的均价与新的强平价，然后判断「强平价是否已经被
 * 价格追上」。求解用二分——函数在 [0,1] 上单调（价格越低，成交越多、强平价越高），
 * 二分 40 次精度足够到 1e-12 量级，且没有任何迭代不动点的风险。</p>
 *
 * <p>本类刻意做成纯静态、无 Spring、无 DB、无时钟：它是整个健康度里最需要被反复
 * 反事实回放验证的一段计算，任何外部依赖都会让它难以在测试与回放中被钉死。</p>
 *
 * <p>金额口径：全部用美元名义额推演，不做 lotSz 取整。取整只会让每层实际张数变少，
 * 从而让强平价更远（更安全），所以「不取整」是保守的那一侧——压力测试宁可略微高估风险。</p>
 */
public final class StressEngine {

    /** 交易所缺省维持保证金率（取不到分层数据时的兜底）。 */
    public static final double DEFAULT_MMR = 0.005d;

    /** 二分迭代次数：40 次把区间压到 1e-12，远小于任何价格精度。 */
    private static final int BISECT_STEPS = 40;

    /**
     * 二分搜索的最大逆行位移（0.999 = 价格跌到原价的 0.1%）。
     *
     * <p>上限不能取 1.0：多头在 x=1 时价格正好是 0，赔率、数量、均价全部退化成 0/0，
     * 可取到的只有 NaN 与 Infinity，把二分的判据污染成「永远不会被强平」。</p>
     */
    private static final double MAX_MOVE = 0.999d;

    private StressEngine() {
    }

    /** 维持保证金率查询：给定合约与张数，返回该档位的 mmr。 */
    @FunctionalInterface
    public interface MmrLookup {
        double mmr(String instId, double contracts);

        /**
         * 恒定 mmr 的兜底实现（无分层数据时用）。
         *
         * <p>只拦截「算不出来」（NaN / 负数 / 无穷），<b>不</b>拦截 0：真实交易所的 mmr 恒大于 0，
         * 但 0 在数学上是合法输入（表示强平价在 0），回放与测试需要能表达它。</p>
         */
        static MmrLookup constant(double mmr) {
            double v = Double.isFinite(mmr) && mmr >= 0d ? mmr : DEFAULT_MMR;
            return (instId, contracts) -> v;
        }
    }

    /**
     * 一台马丁机器人的完整参数（取自建仓快照，或官方 ongoing 的当前参数）。
     *
     * @param anchorPx       首单成交价（层位基准）。已知时传真实首单价，未知时才退回当前 mark
     * @param markPx         当前标记价
     * @param pxSteps        层距（小数，0.01 = 1%）
     * @param pxStepsMult    层距倍数（1 = 等距）
     * @param volMult        加仓金额倍数
     * @param slPct          止损价格百分比（小数，已按杠杆折算过的价格幅度）
     * @param ctVal          每张面值（用于把名义额折成张数去查 mmr；<=0 时用缺省 mmr）
     */
    public record Plan(String instId, boolean longSide, double leverage, double initMarginUsd,
            double safetyMarginUsd, int maxSafetyOrds, double pxSteps, double pxStepsMult, double volMult,
            double tpPct, double slPct, double ctVal, double anchorPx, double markPx) {

        /**
         * 参数是否足以推演。
         *
         * <p>层距类参数（pxSteps / pxStepsMult / volMult）只在<b>确实有加仓层</b>时才是必需的：
         * {@code maxSafetyOrds == 0} 的单层机器人在建仓时压根不会提交 pxSteps（见
         * MartingaleBotService，只有 maxSafetyOrds &gt; 0 才写这几个字段），它的快照里这几个值
         * 本来就没有。若一并要求非零，单层机器人会被判成「参数不可用」，于是强平投影、
         * 止损有效性、生存概率全部退化成 UNKNOWN —— 一台真实在跑的机器人就这样静默失明了。</p>
         */
        public boolean usable() {
            if (!(leverage > 0d) || !(initMarginUsd > 0d) || !(anchorPx > 0d) || !(markPx > 0d)
                    || maxSafetyOrds < 0) {
                return false;
            }
            if (maxSafetyOrds == 0) {
                return true;
            }
            return pxSteps > 0d && pxStepsMult > 0d && volMult > 0d;
        }

        public int layerCount() {
            return Math.max(0, maxSafetyOrds) + 1;
        }
    }

    /** 某一时刻（已成交若干层）的持仓事实。 */
    public record LayerFill(int index, double price, double marginUsd, double notionalUsd) {
    }

    /** 某个成交进度下的持仓投影。 */
    public record Exposure(int layers, double marginUsd, double notionalUsd, double avgPx, double liqPx,
            double stopPx, double distToLiqPct, double distToStopPct) {
    }

    /**
     * 压力投影结果。
     *
     * @param current      当前态：只算首单（或调用方给的已成交层数）
     * @param allFilled    全成交态：所有加仓单都成交后的持仓
     * @param breakMovePct 从当前价继续逆行多少百分比会触发强平（0.05 = 5%）；INFINITY 表示加满也不破
     * @param layersUsable 止损先于下一层触发的最大层数（DCA_LADDER_TRUNCATED 的依据）
     * @param liquidationBeforeStop 强平是否早于止损发生（DCA_UNPROTECTED 的依据）
     * @param fills        逐层明细（价格 / 保证金 / 名义额），供前端画梯子
     */
    public record Result(Exposure current, Exposure allFilled, double breakMovePct, int layersUsable,
            boolean liquidationBeforeStop, List<LayerFill> fills) {

        public boolean usable() {
            return current != null && allFilled != null;
        }
    }

    // ------------------------------------------------------------------ 层位

    /**
     * 逐层价格。
     *
     * <p>第 n 层（n>=1）到上一层的距离是 {@code pxSteps × pxStepsMult^(n-1)}，
     * 所以累计偏移是等比数列求和。pxStepsMult=1 时退化为等差（这也是本地默认值，
     * 见 MartingaleBotService.PX_STEPS_MULT_DEFAULT）。</p>
     */
    public static List<LayerFill> layers(Plan plan) {
        List<LayerFill> out = new ArrayList<>();
        if (!plan.usable()) {
            return out;
        }
        double offset = 0d;
        double step = plan.pxSteps();
        double dir = plan.longSide() ? -1d : 1d;
        for (int n = 0; n <= Math.max(0, plan.maxSafetyOrds()); n++) {
            double price;
            if (n == 0) {
                price = plan.anchorPx();
            } else {
                offset += step;
                price = plan.anchorPx() * (1d + dir * offset);
                step *= plan.pxStepsMult();
            }
            if (!(price > 0d) || !Double.isFinite(price)) {
                break;
            }
            double margin = n == 0 ? plan.initMarginUsd() : plan.safetyMarginUsd() * Math.pow(plan.volMult(), n - 1);
            if (!(margin > 0d) || !Double.isFinite(margin)) {
                break;
            }
            out.add(new LayerFill(n, price, margin, margin * plan.leverage()));
        }
        return out;
    }

    // ------------------------------------------------------------------ 成交判定

    /** 价格跌/涨到 {@code price} 时，前几层已经成交（层位按单调顺序排列）。 */
    public static int filledLayers(List<LayerFill> layers, boolean longSide, double price) {
        int filled = 0;
        for (LayerFill layer : layers) {
            boolean hit = longSide ? layer.price() >= price : layer.price() <= price;
            if (hit) {
                filled = layer.index() + 1;
            } else {
                break;
            }
        }
        return Math.max(1, filled);
    }

    // ------------------------------------------------------------------ 投影

    /** 给定已成交层数，算出这一组持仓的均价、强平价与止损价（距离按当前标记价算）。 */
    public static Exposure exposure(Plan plan, List<LayerFill> layers, int filled, MmrLookup mmrLookup) {
        return exposure(plan, layers, filled, mmrLookup, plan.markPx());
    }

    /**
     * 同上，但距离按调用方给的 {@code markPx} 算。
     *
     * <p>「全成交态」的距离必须按最深层位价格算，而不是按当前标记价：那个态只有在价格
     * 已经走到最深层位时才成立，用今天的价去量它会把风险算成「还有 20% 才爆」，
     * 而实际上价格在场时只剩几步。</p>
     */
    public static Exposure exposure(Plan plan, List<LayerFill> layers, int filled, MmrLookup mmrLookup,
            double markPx) {
        int n = Math.max(1, Math.min(filled, layers.size()));
        double notional = 0d;
        double margin = 0d;
        double contractsBase = 0d;
        for (int i = 0; i < n; i++) {
            LayerFill layer = layers.get(i);
            notional += layer.notionalUsd();
            margin += layer.marginUsd();
            contractsBase += layer.notionalUsd() / layer.price();
        }
        if (!(contractsBase > 0d) || !(notional > 0d)) {
            return null;
        }
        double avgPx = notional / contractsBase;
        double contracts = plan.ctVal() > 0d && avgPx > 0d ? notional / (plan.ctVal() * avgPx) : 0d;
        double mmr = mmrLookup == null ? DEFAULT_MMR : mmrLookup.mmr(plan.instId(), contracts);
        if (!Double.isFinite(mmr) || mmr < 0d) {
            mmr = DEFAULT_MMR;
        }
        double lev = plan.leverage();
        double liqPx = plan.longSide()
                ? avgPx * (1d - 1d / lev + mmr)
                : avgPx * (1d + 1d / lev - mmr);
        double stopPx = plan.slPct() > 0d
                ? (plan.longSide() ? avgPx * (1d - plan.slPct()) : avgPx * (1d + plan.slPct()))
                : 0d;
        double mark = markPx > 0d ? markPx : plan.markPx();
        double distToLiq = liqPx > 0d && mark > 0d ? Math.abs(mark - liqPx) / mark * 100d : 100d;
        double distToStop = stopPx > 0d && mark > 0d ? Math.abs(mark - stopPx) / mark * 100d : Double.NaN;
        return new Exposure(n, margin, notional, avgPx, liqPx, stopPx, distToLiq, distToStop);
    }

    /**
     * 完整压力投影。
     *
     * <p>三个态：当前态（只首单 / 调用方给的实际成交层）、全成交态（所有加仓单打满）、
     * 以及「继续逆行多少会强平」的临界位移。临界位移用二分求解：
     * 函数 g(x) = 价格(x) − 强平价(x) 单调递减（多头），g(0) > 0 且 g(1) < 0 时必有一根。</p>
     */
    public static Result stress(Plan plan, MmrLookup mmrLookup) {
        List<LayerFill> layers = layers(plan);
        if (!plan.usable() || layers.isEmpty()) {
            return new Result(null, null, Double.NaN, 0, false, List.of());
        }
        double deepestPx = layers.get(layers.size() - 1).price();
        Exposure all = exposure(plan, layers, layers.size(), mmrLookup, deepestPx);
        int startingFilled = filledLayers(layers, plan.longSide(), plan.markPx());
        Exposure current = exposure(plan, layers, startingFilled, mmrLookup);
        if (all == null || current == null) {
            return new Result(current, all, Double.NaN, 0, false, layers);
        }
        boolean alreadyBroken = plan.longSide() ? plan.markPx() <= current.liqPx() : plan.markPx() >= current.liqPx();
        double breakMove = alreadyBroken ? 0d : solveBreakMove(plan, layers, mmrLookup);
        int usable = layersUsable(plan, layers, mmrLookup);
        boolean liqBeforeStop = plan.slPct() > 0d && (plan.longSide()
                ? all.liqPx() >= all.stopPx()
                : all.liqPx() <= all.stopPx());
        return new Result(current, all, breakMove, usable, liqBeforeStop, layers);
    }

    private static double solveBreakMove(Plan plan, List<LayerFill> layers, MmrLookup mmrLookup) {
        double lo = 0d;
        double hi = MAX_MOVE;
        double hiValue = gap(plan, layers, hi, mmrLookup);
        if (Double.isNaN(hiValue) || hiValue > 0d) {
            // 价格跌掉 99.9% 都还没碰到强平：报 INFINITY，而不是编一个数。
            return Double.POSITIVE_INFINITY;
        }
        double loValue = gap(plan, layers, lo, mmrLookup);
        if (!Double.isFinite(loValue) || loValue <= 0d) {
            return 0d;
        }
        for (int i = 0; i < BISECT_STEPS; i++) {
            double mid = (lo + hi) / 2d;
            double value = gap(plan, layers, mid, mmrLookup);
            if (!Double.isFinite(value)) {
                hi = mid;
                continue;
            }
            if (value > 0d) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return (lo + hi) / 2d;
    }

    /** g(x) = 位移 x 之后的价格 − 该价格下的强平价。正值 = 还活着。 */
    private static double gap(Plan plan, List<LayerFill> layers, double move, MmrLookup mmrLookup) {
        double price = plan.longSide() ? plan.markPx() * (1d - move) : plan.markPx() * (1d + move);
        if (!(price > 0d)) {
            return Double.NEGATIVE_INFINITY;
        }
        int filled = filledLayers(layers, plan.longSide(), price);
        Exposure e = exposure(plan, layers, filled, mmrLookup);
        if (e == null) {
            return Double.POSITIVE_INFINITY;
        }
        return plan.longSide() ? price - e.liqPx() : e.liqPx() - price;
    }

    /**
     * 止损先于下一层触发之前的最大可用层数。
     *
     * <p>不能用 {@code floor(slPct / pxSteps)} 这种近似：加仓会让均价下移，
     * 止损价也随之移动，必须逐层实测。第 n 层成交后若止损价已经高于第 n+1 层的触发价
     * （多头），说明价格还没到第 n+1 层就被止损了，该层永远不会成交。</p>
     */
    public static int layersUsable(Plan plan, List<LayerFill> layers, MmrLookup mmrLookup) {
        if (plan.slPct() <= 0d) {
            return layers.size();
        }
        for (int n = 1; n < layers.size(); n++) {
            Exposure afterCurrent = exposure(plan, layers, n, mmrLookup);
            if (afterCurrent == null || !(afterCurrent.stopPx() > 0d)) {
                continue;
            }
            double next = layers.get(n).price();
            boolean stopFirst = plan.longSide() ? afterCurrent.stopPx() >= next : afterCurrent.stopPx() <= next;
            if (stopFirst) {
                return n;
            }
        }
        return layers.size();
    }

    // ------------------------------------------------------------------ 给规则层的派生量

    /** 层距是本币 1 小时波动率的多少倍（0.5 以下过密、3 以上过疏）。 */
    public static double stepsInSigma(Plan plan, double sigma1hFrac) {
        if (!(sigma1hFrac > 0d) || !Double.isFinite(sigma1hFrac)) {
            return Double.NaN;
        }
        return plan.pxSteps() / sigma1hFrac;
    }

    /**
     * 打满全部层位的期望耗时（小时）。
     *
     * <p>随机游走里位移与 sqrt(t) 成正比、比例常数就是单位时间的波动率，
     * 所以「走到最深层位所需的位移 Δ」对应的时间是 t ≈ (Δ/σ₁ₕ)²。
     * 这台机器人越密（Δ 越小）或这个币越波动（σ 越大），打满得越快——
     * 而「两小时内就把所有子弹打光」正是马丁最危险的形态，因此这条量纲近似虽粗糙但方向正确，
     * 它只用于该判断，不做精确预测。</p>
     *
     * @param sigma1hFrac 该币 1 小时波动率（小数，0.012 = 1.2%）；不可用时返回 NaN
     */
     public static double expectedFillHours(Plan plan, double sigma1hFrac) {
         if (!(sigma1hFrac > 0d) || !Double.isFinite(sigma1hFrac)) {
             return Double.NaN;
         }
         List<LayerFill> layers = layers(plan);
         if (layers.size() < 2) {
             return 0d;
         }
         double deepest = layers.get(layers.size() - 1).price();
         double move = Math.abs(plan.anchorPx() - deepest) / plan.anchorPx();
         double hours = Math.pow(move / sigma1hFrac, 2d);
         return Double.isFinite(hours) ? hours : Double.NaN;
     }
}