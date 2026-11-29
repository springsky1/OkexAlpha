package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import tools.jackson.databind.JsonNode;
import com.okexalpha.domain.CoinProfile;

/**
 * 按币画像的纯计算层：只做数组上的统计，不碰数据库、不碰 Spring、不读时钟。
 *
 * <p>为什么单独拆出来：健康度 V3 的核心承诺是「阈值来自该币自己的数据」。一旦这些统计混进服务类，
 * 它们就只能靠起一个 Spring 上下文来验证；而绝大多数错误（分位数取错、把简单收益率当对数收益率、
 * 窗口从最老一根而不是最新一根开始）恰恰可以用几十个数字直接锁死。所有方法都是静态、无副作用、
 * 对空输入返回 NaN/null 的。</p>
 *
 * <p>约定：输入价格数组按时间升序。缺数据一律返回 {@link Double#NaN} 或 null，
 * <b>绝不返回 0 冒充「波动为零」</b>——0 波动会让概率折算除零，把风险算成无穷大。</p>
 */
public final class CoinProfileMath {

    /** 插针判定：1 分钟收益超过自身 {@value} 个 sigma 才算插针。 */
    public static final double JUMP_SIGMA = 6d;

    /** 横盘判定：区间宽度小于 {@value} 个「窗口期随机游走标准差」就当作噪声内震荡。 */
    public static final double RANGE_NOISE_MULT = 2d;

    /** 成交额分层：A 档下限（USDT/24h）。 */
    public static final double LIQ_TIER_A_USD = 50_000_000d;

    /** 成交额分层：B 档下限（USDT/24h）。 */
    public static final double LIQ_TIER_B_USD = 5_000_000d;

    /** 薄盘阈值：前 5 档深度不足 1 分钟典型成交额的该比例即视为薄盘。 */
    public static final double THIN_BOOK_RATIO = 0.3d;

    /** 横盘事件统计窗口（1H bar 根数）。 */
    private static final int RANGE_WINDOW_BARS = 24;

    private CoinProfileMath() {
    }

    // ------------------------------------------------------------------ 基础统计

    /** 中位数；空数组返回 NaN。 */
    public static double median(double[] values) {
        if (values == null || values.length == 0) {
            return Double.NaN;
        }
        double[] copy = finite(values);
        if (copy.length == 0) {
            return Double.NaN;
        }
        Arrays.sort(copy);
        int n = copy.length;
        return n % 2 == 1 ? copy[n / 2] : (copy[n / 2 - 1] + copy[n / 2]) / 2d;
    }

    /** 中位数；null/空返回 null（比 NaN 更适合落库判空）。 */
    public static Double medianOrNull(List<Double> values) {
        double[] arr = toArray(values);
        double m = median(arr);
        return Double.isFinite(m) ? m : null;
    }

    /**
     * 分位数（线性插值）。
     *
     * @param q 0~1，超出范围会被夹到边界
     */
    public static double percentile(double[] values, double q) {
        if (values == null || values.length == 0) {
            return Double.NaN;
        }
        double[] copy = finite(values);
        if (copy.length == 0) {
            return Double.NaN;
        }
        Arrays.sort(copy);
        if (copy.length == 1) {
            return copy[0];
        }
        double clamped = Math.max(0d, Math.min(1d, q));
        double rank = clamped * (copy.length - 1);
        int lo = (int) Math.floor(rank);
        int hi = (int) Math.ceil(rank);
        if (lo == hi) {
            return copy[lo];
        }
        double w = rank - lo;
        return copy[lo] * (1d - w) + copy[hi] * w;
    }

    public static Double percentileOrNull(List<Double> values, double q) {
        double p = percentile(toArray(values), q);
        return Double.isFinite(p) ? p : null;
    }

    /**
     * 一批历史值里不超过 {@code value} 的比例（0~1）。用来把「资金费率 0.012%」
     * 换成「该币过去 90 天的第几档」，这是唯一可跨币比较的形态。
     */
    public static Double rank(List<Double> history, Double value) {
        if (history == null || history.isEmpty() || value == null || !Double.isFinite(value)) {
            return null;
        }
        int le = 0;
        int total = 0;
        for (Double v : history) {
            if (v == null || !Double.isFinite(v)) {
                continue;
            }
            total++;
            if (v <= value) {
                le++;
            }
        }
        if (total == 0) {
            return null;
        }
        return (double) le / total;
    }

    /** 样本标准差（n-1）；少于 2 个有效值返回 NaN。 */
    public static double stdDev(double[] xs) {
        if (xs == null) {
            return Double.NaN;
        }
        double[] arr = finite(xs);
        if (arr.length < 2) {
            return Double.NaN;
        }
        double mean = 0d;
        for (double x : arr) {
            mean += x;
        }
        mean /= arr.length;
        double acc = 0d;
        for (double x : arr) {
            double d = x - mean;
            acc += d * d;
        }
        return Math.sqrt(acc / (arr.length - 1));
    }

    /**
     * 抗离群的尺度估计：MAD × 1.4826（正态下与标准差一致）。
     *
     * <p>只在「样本中心附近有足够多样本」时可信；MAD 为 0 说明超过一半的值相同，
     * 这时退回标准差，而不是返回 0（返回 0 会让所有收益都算成插针）。</p>
     */
    public static double robustSigma(double[] xs) {
        double[] arr = finite(xs);
        if (arr.length < 2) {
            return Double.NaN;
        }
        double med = median(arr);
        double[] deviations = new double[arr.length];
        for (int i = 0; i < arr.length; i++) {
            deviations[i] = Math.abs(arr[i] - med);
        }
        double mad = median(deviations);
        if (!(mad > 0)) {
            return stdDev(arr);
        }
        return mad * 1.4826d;
    }

    // ------------------------------------------------------------------ 收益与波动

    /** 对数收益率序列；任一端非正价格则对应位置为 NaN。 */
    public static double[] logReturns(double[] closes) {
        if (closes == null || closes.length < 2) {
            return new double[0];
        }
        double[] out = new double[closes.length - 1];
        for (int i = 1; i < closes.length; i++) {
            double prev = closes[i - 1];
            double cur = closes[i];
            out[i - 1] = (prev > 0 && cur > 0) ? StrictMath.log(cur / prev) : Double.NaN;
        }
        return out;
    }

    /**
     * 1 小时波动率（百分比）：1H 收盘对数收益的标准差 × 100。
     * 这是全方案唯一的价格尺度基准，所有距离类阈值都由它派生。
     */
    public static double sigmaPct(double[] closes) {
        double sd = stdDev(logReturns(closes));
        return Double.isFinite(sd) ? sd * 100d : Double.NaN;
    }

    /**
     * 当前 1H 波动在「过去每一天 1H 波动」中的分位（0~1）。
     *
     * <p>按 24 根 1H 收益切一天，先算每天的自身 sigma，再看最新一天排在历史第几档。
     * 这比「当前 sigma / 全窗口 sigma」稳定：后者在趋势行情里会被自身拉平，永远读不出「异常放大」。</p>
     */
    public static Double sigmaPercentile(double[] closes) {
        return sigmaPercentile(closes, 24);
    }

    /**
     * 同上，但由调用方指定「多少个收益构成一天」。
     *
     * <p>必须显式传入：如果本地只有 4H K 线，一天只有 6 根，按 24 切会把 4 天当成一天，
     * 分位立刻失真。</p>
     */
    public static Double sigmaPercentile(double[] closes, int returnsPerDay) {
        double[] returns = finite(logReturns(closes));
        int bucket = Math.max(1, returnsPerDay);
        if (returns.length < bucket * 6) {
            return null;
        }
        int days = returns.length / bucket;
        double[] daily = new double[days];
        for (int d = 0; d < days; d++) {
            double[] slice = Arrays.copyOfRange(returns, d * bucket, (d + 1) * bucket);
            daily[d] = stdDev(slice);
        }
        double[] history = Arrays.copyOf(daily, days - 1);
        double latest = daily[days - 1];
        if (!Double.isFinite(latest) || finite(history).length < 4) {
            return null;
        }
        return rank(toList(history), latest);
    }

    /** 波动状态：由「当前波动在自身历史中的分位」映射，不用跨币常数。 */
    public static String volRegime(Double sigmaPctl) {
        if (sigmaPctl == null || !Double.isFinite(sigmaPctl)) {
            return CoinProfile.VOL_UNKNOWN;
        }
        if (sigmaPctl < 0.20d) {
            return CoinProfile.VOL_COMPRESSING;
        }
        if (sigmaPctl < 0.80d) {
            return CoinProfile.VOL_NORMAL;
        }
        if (sigmaPctl < 0.95d) {
            return CoinProfile.VOL_EXPANDING;
        }
        return CoinProfile.VOL_EXTREME;
    }

    /** 涨跌不对称：下跌幅度的均值 ÷ 上涨幅度的均值；>1 表示跌得比涨得凶。 */
    public static Double upDownAsym(double[] closes) {
        double[] returns = finite(logReturns(closes));
        if (returns.length < 30) {
            return null;
        }
        double up = 0d;
        double down = 0d;
        int upN = 0;
        int downN = 0;
        for (double r : returns) {
            if (r > 0) {
                up += r;
                upN++;
            } else if (r < 0) {
                down += -r;
                downN++;
            }
        }
        if (upN == 0 || downN == 0) {
            return null;
        }
        double avgUp = up / upN;
        double avgDown = down / downN;
        if (!(avgUp > 0)) {
            return null;
        }
        return avgDown / avgUp;
    }

    /**
     * Kaufman 效率比：|净位移| ÷ 路径长度，0~1。1 表示单边直冲，0 表示来回拉锯。
     * 用于区分「趋势里被扫」和「震荡里被扫」——同样 3% 的逆向移动，前者是风险，后者是噪声。
     */
    public static double efficiencyRatio(double[] closes, int window) {
        if (closes == null || window < 1 || closes.length < window + 1) {
            return Double.NaN;
        }
        int last = closes.length - 1;
        double net = Math.abs(closes[last] - closes[last - window]);
        double path = 0d;
        for (int i = last - window + 1; i <= last; i++) {
            path += Math.abs(closes[i] - closes[i - 1]);
        }
        if (!(path > 0) || !Double.isFinite(net)) {
            return Double.NaN;
        }
        return Math.min(1d, net / path);
    }

    /** ATR 占价格百分比（传入 1m 的 high/low/close 数组）。 */
    public static double atrPct(double[] highs, double[] lows, double[] closes) {
        int n = Math.min(highs == null ? 0 : highs.length, Math.min(lows == null ? 0 : lows.length,
                closes == null ? 0 : closes.length));
        if (n < 2) {
            return Double.NaN;
        }
        double sum = 0d;
        int used = 0;
        for (int i = 1; i < n; i++) {
            double h = highs[i];
            double l = lows[i];
            double prevClose = closes[i - 1];
            if (!Double.isFinite(h) || !Double.isFinite(l) || !Double.isFinite(prevClose) || h <= 0 || l <= 0) {
                continue;
            }
            double tr = Math.max(h - l, Math.max(Math.abs(h - prevClose), Math.abs(l - prevClose)));
            sum += tr;
            used++;
        }
        double lastClose = closes[n - 1];
        if (used == 0 || !(lastClose > 0)) {
            return Double.NaN;
        }
        return (sum / used) / lastClose * 100d;
    }

    /**
     * 30 天插针次数：1 分钟收益绝对值超过自身 {@link #JUMP_SIGMA} 倍 sigma 的根数。
     * 样本不足 30 根返回 null（不是 0——0 会被读成「从不插针」）。
     *
     * <p>尺度用 MAD（中位绝对偏差 × 1.4826）而不是样本标准差。一个真实插针会把标准差
     * 自己顶高：60 根样本里塞进一次 2 倍瞬时价（对数收益 0.69），sigma 会被抬到 0.13，
     * 6σ 门槛随之变成 0.77 &gt; 0.69，这根插针反而测不出来（掩蔽效应）。
     * MAD 只由中间那批正常波动决定，插针再大也几乎不动它；只有 MAD 退化成 0
     * （超过一半收益完全相同）时才退回标准差。</p>
     */
    public static Integer jumpCount(double[] closes) {
        double[] returns = finite(logReturns(closes));
        if (returns.length < 30) {
            return null;
        }
        double sd = robustSigma(returns);
        if (!(sd > 0)) {
            return 0;
        }
        int count = 0;
        double limit = JUMP_SIGMA * sd;
        for (double r : returns) {
            if (Math.abs(r) > limit) {
                count++;
            }
        }
        return count;
    }

    /**
     * 双向最大反向反弹（%）：一轮行情里「逆着你最痛的幅度」。
     *
     * <p>分别算「从最低点向上弹多少」和「从最高点向下砸多少」取大者，方向无关，
     * 因为马丁既可能做多也可能做空。它回答的是：加仓网格和止损至少要能扛住多大的一脚。</p>
     */
    public static double worstAdverseBouncePct(double[] highs, double[] lows) {
        int n = Math.min(highs == null ? 0 : highs.length, lows == null ? 0 : lows.length);
        if (n < 2) {
            return Double.NaN;
        }
        double minLow = Double.NaN;
        double maxHigh = Double.NaN;
        double worst = 0d;
        for (int i = 0; i < n; i++) {
            double h = highs[i];
            double l = lows[i];
            if (!Double.isFinite(h) || !Double.isFinite(l) || h <= 0 || l <= 0) {
                continue;
            }
            if (Double.isNaN(minLow) || l < minLow) {
                minLow = l;
            }
            if (Double.isNaN(maxHigh) || h > maxHigh) {
                maxHigh = h;
            }
            if (minLow > 0) {
                worst = Math.max(worst, (h - minLow) / minLow);
            }
            if (maxHigh > 0) {
                worst = Math.max(worst, (maxHigh - l) / maxHigh);
            }
        }
        if (!Double.isFinite(worst)) {
            return Double.NaN;
        }
        return worst * 100d;
    }

    /**
     * 横盘持续时长中位数（毫秒）：连续多少根 1H 落在「噪声内区间」里。
     *
     * <p>这里的区间阈值随币种缩放：{@code 2 × sigma1h × sqrt(24)}。BTC 与土狗的绝对区间宽度差两个数量级，
     * 但「相对自身噪声」这层含义是共同的。</p>
     */
    public static Long rangeDurationP50Ms(double[] highs, double[] lows, double sigma1hPct, long barMs) {
        int n = Math.min(highs == null ? 0 : highs.length, lows == null ? 0 : lows.length);
        if (n < RANGE_WINDOW_BARS * 2 || !(sigma1hPct > 0) || barMs <= 0) {
            return null;
        }
        double noise = RANGE_NOISE_MULT * (sigma1hPct / 100d) * Math.sqrt(RANGE_WINDOW_BARS);
        if (!(noise > 0)) {
            return null;
        }
        boolean[] ranging = new boolean[n];
        for (int i = RANGE_WINDOW_BARS - 1; i < n; i++) {
            double hi = Double.NEGATIVE_INFINITY;
            double lo = Double.POSITIVE_INFINITY;
            double sum = 0d;
            int cnt = 0;
            for (int j = i - RANGE_WINDOW_BARS + 1; j <= i; j++) {
                if (!Double.isFinite(highs[j]) || !Double.isFinite(lows[j]) || highs[j] <= 0 || lows[j] <= 0) {
                    continue;
                }
                hi = Math.max(hi, highs[j]);
                lo = Math.min(lo, lows[j]);
                sum += (highs[j] + lows[j]) / 2d;
                cnt++;
            }
            if (cnt < RANGE_WINDOW_BARS || !(sum > 0)) {
                continue;
            }
            double mean = sum / cnt;
            ranging[i] = (hi - lo) / mean <= noise;
        }
        List<Double> runs = new ArrayList<>();
        int run = 0;
        for (int i = 0; i < n; i++) {
            if (ranging[i]) {
                run++;
            } else {
                if (run >= RANGE_WINDOW_BARS) {
                    runs.add((double) run * barMs);
                }
                run = 0;
            }
        }
        if (run >= RANGE_WINDOW_BARS) {
            runs.add((double) run * barMs);
        }
        Double med = medianOrNull(runs);
        return med == null ? null : Math.round(med);
    }

    // ------------------------------------------------------------------ 盘口

    /**
     * 买一卖一相对中价点差（bps）。盘口缺失或一侧空返回 NaN——
     * 调用方必须当成「不可知」，绝不能当成 0 点差。
     */
    public static double spreadBps(JsonNode book) {
        Double bid = bestPrice(book, "bids");
        Double ask = bestPrice(book, "asks");
        if (bid == null || ask == null || bid <= 0 || ask <= 0) {
            return Double.NaN;
        }
        double mid = (bid + ask) / 2d;
        if (!(mid > 0)) {
            return Double.NaN;
        }
        return (ask - bid) / mid * 10_000d;
    }

    /**
     * 买盘最优价（取最大，兼容未排序返回）。
     *
     * <p>side 同时接受 bids/asks 与 bid/ask 两种写法：OKX 返回复数，调用方常按单数写，
     * 容忍这一种差异比让人踩一次「永远返回 null」划算。</p>
     */
    public static Double bestPrice(JsonNode book, String side) {
        if (book == null || side == null) {
            return null;
        }
        boolean isBid = side.startsWith("bid");
        JsonNode levels = book.path(side);
        if (!levels.isArray() || levels.isEmpty()) {
            levels = book.path(isBid ? "bids" : "asks");
        }
        if (!levels.isArray() || levels.isEmpty()) {
            return null;
        }
        Double best = null;
        for (JsonNode level : levels) {
            if (!level.isArray() || level.size() < 1) {
                continue;
            }
            double px = level.get(0).asDouble(0d);
            if (!(px > 0)) {
                continue;
            }
            if (best == null) {
                best = px;
            } else if (isBid) {
                best = Math.max(best, px);
            } else {
                best = Math.min(best, px);
            }
        }
        return best;
    }

    /**
     * 前 N 档名义额（USDT，双边合计）。
     *
     * <p>盘口 sz 是<b>张数</b>不是币数，必须乘 ctVal；反向合约的 ctVal 单位是 USD，乘出来已经是名义额。</p>
     */
    public static double topDepthNotional(JsonNode book, int levels, double ctValPerContract) {
        if (book == null || levels <= 0) {
            return Double.NaN;
        }
        double ctVal = ctValPerContract > 0 ? ctValPerContract : 1d;
        double bids = sideNotional(book.path("bids"), levels, ctVal);
        double asks = sideNotional(book.path("asks"), levels, ctVal);
        if (!Double.isFinite(bids) || !Double.isFinite(asks)) {
            return Double.NaN;
        }
        return bids + asks;
    }

    private static double sideNotional(JsonNode side, int levels, double ctVal) {
        if (side == null || !side.isArray()) {
            return 0d;
        }
        double sum = 0d;
        int used = 0;
        for (JsonNode level : side) {
            if (used >= levels) {
                break;
            }
            if (!level.isArray() || level.size() < 2) {
                continue;
            }
            double px = level.get(0).asDouble(0d);
            double sz = level.get(1).asDouble(0d);
            if (px > 0 && sz > 0) {
                sum += px * sz * ctVal;
                used++;
            }
        }
        return sum;
    }

    // ------------------------------------------------------------------ 分层

    /** 成交额分层：A ≥ 50M、B ≥ 5M、其余 C（缺数据也归 C，宁可保守）。 */
    public static String liquidityTier(Double turnoverUsd24h) {
        if (turnoverUsd24h == null || !(turnoverUsd24h > 0)) {
            return CoinProfile.TIER_C;
        }
        if (turnoverUsd24h >= LIQ_TIER_A_USD) {
            return CoinProfile.TIER_A;
        }
        if (turnoverUsd24h >= LIQ_TIER_B_USD) {
            return CoinProfile.TIER_B;
        }
        return CoinProfile.TIER_C;
    }

    // ------------------------------------------------------------------ 工具

    /** 去掉 NaN/Inf 的紧凑拷贝。 */
    public static double[] finite(double[] xs) {
        if (xs == null || xs.length == 0) {
            return new double[0];
        }
        int keep = 0;
        for (double x : xs) {
            if (Double.isFinite(x)) {
                keep++;
            }
        }
        double[] out = new double[keep];
        int k = 0;
        for (double x : xs) {
            if (Double.isFinite(x)) {
                out[k++] = x;
            }
        }
        return out;
    }

    public static double[] toArray(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return new double[0];
        }
        double[] out = new double[values.size()];
        int k = 0;
        for (Double v : values) {
            if (v != null && Double.isFinite(v)) {
                out[k++] = v;
            }
        }
        return k == out.length ? out : Arrays.copyOf(out, k);
    }

    public static List<Double> toList(double[] xs) {
        List<Double> out = new ArrayList<>(xs == null ? 0 : xs.length);
        if (xs != null) {
            for (double x : xs) {
                out.add(x);
            }
        }
        return out;
    }
}
