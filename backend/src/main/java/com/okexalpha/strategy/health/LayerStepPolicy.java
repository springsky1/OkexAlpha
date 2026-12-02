package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;

/**
 * 马丁加仓层距的「按币自适应」策略（纯静态、无 Spring、无 DB、无时钟）。
 *
 * <p>为什么不能用固定层距：层距 3% 对 BTC（1 小时波动约 0.45%）等于 6.7 倍小时波动，
 * 一台机器人可能几天都等不到第二层（资金闲置、止盈目标却按均价算）；
 * 对 1 小时波动 3% 的小币则只值 1 倍小时波动，几小时内就打满全部层位——
 * 这正是马丁最危险的形态（弹药在单边行情里被一次性打光，然后满仓扛单到强平）。</p>
 *
 * <p>所以层距取该币自身的波动尺度：{@code 2 × sigma1h}，再夹在 [0.8%, 6%] 之间。
 * 下限 0.8% 防止层位密到被手续费与点差吃掉（实测小币点差中位 3~10bp，层距 0.3% 时止盈目标还不够付两次吃单）；
 * 上限 6% 防止冷门币 sigma 虚高（插针把样本标准差撑大）时层距被推到永远打不满。</p>
 *
 * <p>样本不足（sigma 取不到）时不猜，直接沿用配置值，并把来源标成 {@code CONFIG}——
 * 让「这条层距是人定的还是算出来的」在参数快照里可查。</p>
 */
public final class LayerStepPolicy {

    /** 层距下限（%）：低于它手续费与点差会吃掉止盈空间。 */
    public static final double MIN_STEP_PCT = 0.8d;
    /** 层距上限（%）：高于它层位基本等不到成交。 */
    public static final double MAX_STEP_PCT = 6.0d;
    /** 层距相对 1 小时波动的目标倍数。 */
    public static final double SIGMA_MULTIPLE = 2.0d;

    /** 来源标记：层距由本币 1h 波动算出的。 */
    public static final String SOURCE_SIGMA = "SIGMA";
    /** 来源标记：sigma 不可用，沿用策略配置值。 */
    public static final String SOURCE_CONFIG = "CONFIG";

    private LayerStepPolicy() {
    }

    /**
     * 一次层距决策的结果。
     *
     * @param stepPct           实际使用的层距（%），已夹在 [0.8, 6]
     * @param source            SIGMA / CONFIG
     * @param sigma1hPct        参与计算的 1 小时波动（%）；不可用时 null
     * @param configuredStepPct 策略里配置的原始层距（%），留档用于对比
     * @param stepsInSigma      层距是本币小时波动的多少倍；不可用时 null
     * @param warnings          建仓前就能判定的结构性警告（止损覆盖不到层位等）
     */
    public record Decision(double stepPct, String source, Double sigma1hPct, double configuredStepPct,
            Double stepsInSigma, List<String> warnings) {
    }

    /**
     * 按币的波动尺度决定层距。
     *
     * @param sigma1hPct        该币 1 小时对数收益标准差（%）；null / 非正 / 非有限时退回配置值
     * @param configuredStepPct 策略配置的层距（%），非正时按 {@link #MIN_STEP_PCT} 处理
     * @param stopLossPct       策略止损（亏掉已用保证金的 %），0 表示无止损
     * @param leverage          杠杆，用于把止损折算成价格幅度
     * @param maxLayers         最多层数（含首仓），决定止损需要覆盖几层
     */
    public static Decision decide(Double sigma1hPct, double configuredStepPct, double stopLossPct, int leverage,
            int maxLayers) {
        double configured = configuredStepPct > 0d && Double.isFinite(configuredStepPct)
                ? configuredStepPct
                : MIN_STEP_PCT;
        boolean sigmaUsable = sigma1hPct != null && sigma1hPct > 0d && Double.isFinite(sigma1hPct);
        double stepPct = sigmaUsable ? clamp(SIGMA_MULTIPLE * sigma1hPct) : configured;
        String source = sigmaUsable ? SOURCE_SIGMA : SOURCE_CONFIG;
        Double stepsInSigma = sigmaUsable ? round4(stepPct / sigma1hPct) : null;

        List<String> warnings = new ArrayList<>();
        double priceStopPct = stopLossPct > 0d ? stopLossPct / Math.max(1, leverage) : 0d;
        int layers = Math.max(1, maxLayers);
        if (layers > 1 && priceStopPct > 0d) {
            if (priceStopPct <= stepPct) {
                warnings.add("止损价格幅度 " + round4(priceStopPct) + "% 小于加仓层距 " + round4(stepPct)
                        + "%：第 1 次加仓永远等不到，止损会先触发");
            } else {
                int covered = (int) Math.floor(priceStopPct / stepPct) + 1;
                if (covered < layers) {
                    warnings.add("止损价格幅度 " + round4(priceStopPct) + "% 只覆盖 " + Math.min(covered, layers)
                            + "/" + layers + " 层，剩余层位在止损前不会成交");
                }
            }
        }
        return new Decision(round4(stepPct), source, sigmaUsable ? round4(sigma1hPct) : null,
                round4(configured), stepsInSigma, List.copyOf(warnings));
    }

    /** 夹在 [MIN_STEP_PCT, MAX_STEP_PCT]。 */
    public static double clamp(double stepPct) {
        if (!Double.isFinite(stepPct)) {
            return MIN_STEP_PCT;
        }
        return Math.min(MAX_STEP_PCT, Math.max(MIN_STEP_PCT, stepPct));
    }

    private static double round4(double value) {
        if (!Double.isFinite(value)) {
            return value;
        }
        return Math.round(value * 10000d) / 10000d;
    }
}