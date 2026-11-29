package com.okexalpha.strategy.health;

/**
 * 把「距离」折算成「概率」的公共数学。
 *
 * <p>整个健康度体系里最重要的一次口径统一就发生在这里。所有距离类判断——距强平、距止损、
 * 机器人继续逆行多远会爆、层位还剩几层可用——如果直接用百分比，就必须给每个币单独配一套阈值，
 * 而阈值一旦写死就立刻失真：15% 对 BTC 等于四次标准差（永不触发），对某个新上市的小币等于半小时的噪声。
 * </p>
 *
 * <p>所以统一换算成「在未来 H 小时内，价格走到那个位置」的概率。假设价格服从零漂移的布朗运动，
 * 则终点分布在 ln 意义下近似正态，位移 D 对应 k 个标准差，双侧尾部概率就是 2Φ(−k)。
 * H 用 4 小时是刻意的：它比健康检查的轮询间隔长得多（不会因为一次抖动就报警），
 * 又比大多数持仓的计划周期短（还来得及处置）。</p>
 */
public final class ProbMath {

    /** 默认的概率折算视窗（小时）。 */
    public static final double DEFAULT_HORIZON_HOURS = 4d;

    private ProbMath() {
    }

    /**
     * 位移折成 k（几个标准差）。
     *
     * @param distanceFrac 位移占当前价的比例（0.05 = 5%），必须为正
     * @param sigma1hFrac  该币 1 小时对数收益标准差（0.012 = 1.2%）
     * @param horizonHours 视窗小时数
     * @return k；任一输入不可用时返回 NaN（调用方必须据此放弃概率判断，而不是当成 k=0）
     */
    public static double k(double distanceFrac, double sigma1hFrac, double horizonHours) {
        if (!(distanceFrac > 0d) || !(sigma1hFrac > 0d) || !(horizonHours > 0d)
                || !Double.isFinite(distanceFrac) || !Double.isFinite(sigma1hFrac)) {
            return Double.NaN;
        }
        return distanceFrac / (sigma1hFrac * Math.sqrt(horizonHours));
    }

    /** 双侧尾部概率 2Φ(−k)：价格在视窗内触及该位置的概率上界。 */
    public static double twoSidedTail(double k) {
        if (!Double.isFinite(k)) {
            return Double.NaN;
        }
        if (k <= 0d) {
            return 1d;
        }
        return Math.min(1d, 2d * normalCdf(-k));
    }

    /** 一步到位：距离 + 波动 + 视窗 → 概率。 */
    public static double touchProbability(double distanceFrac, double sigma1hFrac, double horizonHours) {
        double k = k(distanceFrac, sigma1hFrac, horizonHours);
        return Double.isNaN(k) ? Double.NaN : twoSidedTail(k);
    }

    /**
     * 趋势修正因子。
     *
     * <p>零漂移假设在强趋势里会低估风险：价格不是随机游走，而是在单边推进。
     * 用 Kaufman 效率比 er（0 = 纯噪声，1 = 一条直线）把有效波动放大：
     * er 超过 0.5 之后每多 0.1 就把 sigma 抬 20%，上限 3 倍。</p>
     */
    public static double trendFactor(double efficiencyRatio) {
        if (!Double.isFinite(efficiencyRatio) || efficiencyRatio <= 0.5d) {
            return 1d;
        }
        double factor = 1d + 2d * (efficiencyRatio - 0.5d);
        return Math.max(1d, Math.min(3d, factor));
    }

    /** 标准正态分布函数 Φ（Abramowitz-Stegun 7.1.26，绝对误差 < 1.5e-7，足够做阈值判断）。 */
    public static double normalCdf(double x) {
        if (Double.isNaN(x)) {
            return Double.NaN;
        }
        if (x == Double.POSITIVE_INFINITY) {
            return 1d;
        }
        if (x == Double.NEGATIVE_INFINITY) {
            return 0d;
        }
        double t = 1d / (1d + 0.2316419d * Math.abs(x));
        double poly = t * (0.319381530d + t * (-0.356563782d + t * (1.781477937d
                + t * (-1.821255978d + t * 1.330274429d))));
        double pdf = Math.exp(-x * x / 2d) / Math.sqrt(2d * Math.PI);
        double cdf = 1d - pdf * poly;
        return x >= 0d ? cdf : 1d - cdf;
    }

    /** 把「未来 H 小时打满全部层位」换算成期望耗时（小时），与 StressEngine 的口径保持一致。 */
    public static double hoursToMove(double moveFrac, double sigma1hFrac) {
        if (!(sigma1hFrac > 0d) || !(moveFrac >= 0d) || !Double.isFinite(sigma1hFrac)) {
            return Double.NaN;
        }
        return Math.pow(moveFrac / sigma1hFrac, 2d);
    }
}

