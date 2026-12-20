package com.okexalpha.strategy.health;

import java.util.List;

/**
 * 开仓前的「方向确认闸」：判断顺向马丁此刻还值不值得开。
 *
 * <p>为什么需要：2026-12-05~12-06 的真实亏损归因显示，20 个新开空单全部开在
 * BTC 自 60179 跌到 40762（−32%）之后的底部区域，随后 16.8% 反弹把空单全部套住。
 * 回测在这些窗口里胜率 80%~94%，因为窗口本身就是单边下跌；一旦行情反转，
 * 顺势马丁的「逆势加仓」立刻变成「顺向摊平亏损」。</p>
 *
 * <p>所以开仓前先看该币最近 72 小时的 1H 走势，两条都必须过：</p>
 * <ol>
 *   <li><b>行情没走完</b>：顺势方向已经跑出的幅度不能超过 {@code maxDriftPct}（默认 15%）。
 *       做空要求「自 72h 高点只跌了不到 15%」；跌了 32% 再去空，是接反转的刀。</li>
 *   <li><b>短期动能还在</b>：做空要求现价仍在 24 小时均线下方（做多反之），
 *       避免在已经反弹的时点继续放空。</li>
 * </ol>
 *
 * <p>纯静态：不碰 Spring / DB / 时钟，便于单测覆盖。</p>
 */
public final class EntryDirectionGate {

    /** 观察窗口（小时）。72h 覆盖「一段主跌/主升 + 一次反弹」的典型形态。 */
    public static final int DEFAULT_WINDOW_HOURS = 72;
    /** 短期均线根数（1H）。 */
    public static final int DEFAULT_MOMENTUM_BARS = 24;
    /** 顺势方向已走出的最大幅度（%）；超过即认为行情末端，不开仓。 */
    public static final double DEFAULT_MAX_DRIFT_PCT = 15d;
    /** 参与判断的最少根数，不足则直接判不通过（fail-closed）。 */
    public static final int MIN_BARS = 24;

    private EntryDirectionGate() {
    }

    /** 一根 1H K 线（只用到 high / low / close）。 */
    public record Bar(double high, double low, double close) {
    }

    /**
     * 一次闸门判断的结果。
     *
     * @param allowed     是否允许开仓
     * @param reason      不通过的原因（通过时为 "通过"）
     * @param side        被判断的方向
     * @param bars        参与判断的 K 线根数
     * @param lastPx      最新收盘价
     * @param windowHigh  窗口内最高价
     * @param windowLow   窗口内最低价
     * @param driftPct    顺势方向已走出的幅度（%）
     * @param smaPx       短期均线价
     * @param maxDriftPct 判定阈值（%）
     */
    public record Decision(boolean allowed, String reason, String side, int bars, double lastPx,
            double windowHigh, double windowLow, double driftPct, double smaPx, double maxDriftPct) {
    }

    public static Decision decide(String side, List<Bar> bars) {
        return decide(side, bars, DEFAULT_MAX_DRIFT_PCT, DEFAULT_MOMENTUM_BARS);
    }

    public static Decision decide(String side, List<Bar> bars, double maxDriftPct, int momentumBars) {
        boolean shortSide = !"long".equalsIgnoreCase(side);
        String normSide = shortSide ? "short" : "long";
        int n = bars == null ? 0 : bars.size();
        if (n < MIN_BARS) {
            return new Decision(false, "1H 样本不足（" + n + "/" + MIN_BARS + "），无法确认方向", normSide, n,
                    Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, maxDriftPct);
        }
        double windowHigh = Double.NEGATIVE_INFINITY;
        double windowLow = Double.POSITIVE_INFINITY;
        for (Bar b : bars) {
            windowHigh = Math.max(windowHigh, b.high());
            windowLow = Math.min(windowLow, b.low());
        }
        double lastPx = bars.get(n - 1).close();
        int m = Math.min(Math.max(1, momentumBars), n);
        double sum = 0d;
        for (int i = n - m; i < n; i++) {
            sum += bars.get(i).close();
        }
        double sma = sum / m;

        if (!(lastPx > 0d)) {
            return new Decision(false, "最新收盘价不可用", normSide, n, lastPx, windowHigh, windowLow,
                    Double.NaN, sma, maxDriftPct);
        }

        if (shortSide) {
            double driftPct = windowHigh > 0d ? (windowHigh - lastPx) / windowHigh * 100d : 0d;
            if (driftPct > maxDriftPct) {
                return new Decision(false, "自 72h 高点 " + r(windowHigh) + " 已下跌 " + r(driftPct)
                        + "%（> " + r(maxDriftPct) + "%），行情或已走完，不做追空", normSide, n, lastPx,
                        windowHigh, windowLow, driftPct, sma, maxDriftPct);
            }
            if (lastPx > sma) {
                return new Decision(false, "价格 " + r(lastPx) + " 在 " + m + " 小时均线 " + r(sma)
                        + " 上方（偏离 " + r((lastPx / sma - 1d) * 100d) + "%），短期动能未转弱，不做空", normSide, n,
                        lastPx, windowHigh, windowLow, driftPct, sma, maxDriftPct);
            }
            return new Decision(true, "通过：自 72h 高点回撤 " + r(driftPct) + "%，价格在 " + m + " 小时均线下方",
                    normSide, n, lastPx, windowHigh, windowLow, driftPct, sma, maxDriftPct);
        }

        double driftPct = windowLow > 0d ? (lastPx - windowLow) / windowLow * 100d : 0d;
        if (driftPct > maxDriftPct) {
            return new Decision(false, "自 72h 低点 " + r(windowLow) + " 已上涨 " + r(driftPct)
                    + "%（> " + r(maxDriftPct) + "%），行情或已走完，不做追多", normSide, n, lastPx,
                    windowHigh, windowLow, driftPct, sma, maxDriftPct);
        }
        if (lastPx < sma) {
            return new Decision(false, "价格 " + r(lastPx) + " 在 " + m + " 小时均线 " + r(sma)
                    + " 下方（偏离 " + r((lastPx / sma - 1d) * 100d) + "%），短期动能未转强，不做多", normSide, n,
                    lastPx, windowHigh, windowLow, driftPct, sma, maxDriftPct);
        }
        return new Decision(true, "通过：自 72h 低点反弹 " + r(driftPct) + "%，价格在 " + m + " 小时均线上方",
                normSide, n, lastPx, windowHigh, windowLow, driftPct, sma, maxDriftPct);
    }

    private static double r(double value) {
        if (!Double.isFinite(value)) {
            return value;
        }
        return Math.round(value * 10000d) / 10000d;
    }
}
