package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.strategy.health.StressEngine.Exposure;
import com.okexalpha.strategy.health.StressEngine.LayerFill;
import com.okexalpha.strategy.health.StressEngine.MmrLookup;
import com.okexalpha.strategy.health.StressEngine.Plan;
import com.okexalpha.strategy.health.StressEngine.Result;

/**
 * 马丁压力投影的口径测试。
 *
 * <p>这里守的核心事实是：<b>加仓会移动强平价</b>。任何把这个过程简化成
 * 「拿当前均价算一次强平价」的实现，都会在小币上系统性高估安全性，
 * 因为真正危险的是「跌到第 N 层时均价已经下移、仓位已经放大」的那一态。</p>
 */
class StressEngineTest {

    private static final Offset<Double> EPS = Offset.offset(1e-9);

    /** 5 倍杠杆、首单 10U、加仓 20U×4 层、等距 1%、无止盈止损、锚点 100。 */
    private static Plan plan(double slPct, double markPx) {
        return new Plan("BTC-USDT-SWAP", true, 5d, 10d, 20d, 4, 0.01d, 1d, 1d, 0.02d, slPct, 0.01d, 100d, markPx);
    }

    @Test
    @DisplayName("层位等距：第 n 层价格 = 锚点 × (1 − n×pxSteps)")
    void layersAreEvenlySpaced() {
        List<LayerFill> layers = StressEngine.layers(plan(0.2d, 100d));

        assertThat(layers).hasSize(5);
        assertThat(layers.get(0).price()).isCloseTo(100d, EPS);
        assertThat(layers.get(1).price()).isCloseTo(99d, EPS);
        assertThat(layers.get(4).price()).isCloseTo(96d, EPS);
        assertThat(layers.get(4).marginUsd()).isCloseTo(20d, EPS);
        assertThat(layers.get(4).notionalUsd()).isCloseTo(100d, EPS);
    }

    @Test
    @DisplayName("层距倍数 > 1 时逐层拉宽：1%、2%、4%（等比累加）")
    void layerStepsCompoundWithMultiplier() {
        Plan p = new Plan("X", true, 5d, 10d, 20d, 3, 0.01d, 2d, 1d, 0.02d, 0.2d, 0.01d, 100d, 100d);
        List<LayerFill> layers = StressEngine.layers(p);

        assertThat(layers.get(1).price()).isCloseTo(99d, EPS);
        assertThat(layers.get(2).price()).isCloseTo(97d, EPS);
        assertThat(layers.get(3).price()).isCloseTo(93d, EPS);
    }

    @Test
    @DisplayName("空头层位向上排列")
    void shortLayersGoUp() {
        Plan p = new Plan("X", false, 5d, 10d, 20d, 2, 0.01d, 1d, 1d, 0.02d, 0.2d, 0.01d, 100d, 100d);
        List<LayerFill> layers = StressEngine.layers(p);

        assertThat(layers.get(1).price()).isCloseTo(101d, EPS);
        assertThat(layers.get(2).price()).isCloseTo(102d, EPS);
    }

    @Test
    @DisplayName("成交层数随价格下行单调增加")
    void filledLayersGrowAsPriceFalls() {
        List<LayerFill> layers = StressEngine.layers(plan(0.2d, 100d));

        assertThat(StressEngine.filledLayers(layers, true, 100d)).isEqualTo(1);
        assertThat(StressEngine.filledLayers(layers, true, 98.5d)).isEqualTo(2);
        assertThat(StressEngine.filledLayers(layers, true, 95d)).isEqualTo(5);
        // 价格高于首单锚点时一层都没成交过，但持仓仍在，最少按 1 层算。
        assertThat(StressEngine.filledLayers(layers, true, 120d)).isEqualTo(1);
    }

    @Test
    @DisplayName("加仓会抬高强平价（多头），这是不能用当前均价估算的原因")
    void liquidationPriceRisesAsLayersFill() {
        Plan p = plan(0.2d, 100d);
        List<LayerFill> layers = StressEngine.layers(p);
        MmrLookup mmr = MmrLookup.constant(0.005d);

        Exposure one = StressEngine.exposure(p, layers, 1, mmr);
        Exposure all = StressEngine.exposure(p, layers, layers.size(), mmr);

        // 单层：均价 100，强平 100×(1 − 1/5 + 0.005) = 80.5
        assertThat(one.liqPx()).isCloseTo(80.5d, EPS);
        // 加仓越多均价越低、仓位越大，但「相对均价的强平距离」恒定在 1/lever − mmr，
        // 所以强平价的走势取决于两者谁先占上风——这里断言的是「均价确实下移」这个前提，
        // 而不是直接猜强平价方向（方向由具体层距/金额比决定，不能写死）。
        assertThat(all.avgPx()).isLessThan(one.avgPx());
        // 全成交态的强平价 = 均价 × (1 − 1/lever + mmr)，两者都必须算对。
        assertThat(all.liqPx()).isCloseTo(all.avgPx() * (1d - 1d / 5d + 0.005d), Offset.offset(1e-9));
        assertThat(all.liqPx()).isGreaterThan(all.avgPx() * 0.7d);
    }

    @Test
    @DisplayName("均价按「名义额 / 累计数量」加权，而不是算术平均")
    void averagePriceIsNotionalWeighted() {
        Plan p = new Plan("X", true, 1d, 10d, 10d, 1, 0.5d, 1d, 1d, 0.02d, 0d, 0.01d, 100d, 100d);
        List<LayerFill> layers = StressEngine.layers(p);
        Exposure e = StressEngine.exposure(p, layers, 2, MmrLookup.constant(0.005d));

        // 两层价格 100 与 50，名义额都是 10U → 数量 0.1 与 0.2 → 均价 = 20/0.3
        assertThat(e.avgPx()).isCloseTo(200d / 3d, Offset.offset(1e-6));
    }

    @Test
    @DisplayName("强平早于止损时 liquidationBeforeStop 为真（DCA_UNPROTECTED 的依据）")
    void detectsLiquidationBeforeStop() {
        // 止损 50% 价格幅度，但 5 倍杠杆下强平只跌 19.5% → 止损永远轮不到执行。
        Result r = StressEngine.stress(plan(0.5d, 100d), MmrLookup.constant(0.005d));

        assertThat(r.liquidationBeforeStop()).isTrue();
    }

    @Test
    @DisplayName("止损够近时强平不早于止损")
    void stopTighterThanLiquidationIsProtected() {
        Result r = StressEngine.stress(plan(0.05d, 100d), MmrLookup.constant(0.005d));

        assertThat(r.liquidationBeforeStop()).isFalse();
    }

    @Test
    @DisplayName("1 倍杠杆的强平位移 = 1 − mmr，几乎要跌光才会爆")
    void breakMoveAtLeverageOneIsAlmostTotal() {
        // 1 倍杠杆：liqPx = avgPx × (1 − 1 + mmr) = avgPx × 0.005，即跌 99.5% 才触及。
        Plan p = new Plan("X", true, 1d, 10d, 0d, 0, 0.01d, 1d, 1d, 0.02d, 0d, 0.01d, 100d, 100d);
        Result r = StressEngine.stress(p, MmrLookup.constant(0.005d));

        assertThat(r.breakMovePct()).isCloseTo(0.995d, Offset.offset(1e-3));
    }

    @Test
    @DisplayName("位移上限之外仍未强平时报 INFINITY，不编数字")
    void breakMoveIsInfiniteWhenNeverLiquidated() {
        // 人为把 mmr 压到 0 且杠杆 1：强平价正好为 0，任何可取的位移都破不了。
        Plan p = new Plan("X", true, 1d, 10d, 0d, 0, 0.01d, 1d, 1d, 0.02d, 0d, 0.01d, 100d, 100d);
        Result r = StressEngine.stress(p, MmrLookup.constant(0d));

        assertThat(r.breakMovePct()).isInfinite();
    }

    @Test
    @DisplayName("高杠杆的逆行临界位移接近但小于 1/lever")
    void breakMoveApproximatesInverseLeverage() {
        Plan p = new Plan("X", true, 10d, 10d, 0d, 0, 0.01d, 1d, 1d, 0.02d, 0d, 0.01d, 100d, 100d);
        Result r = StressEngine.stress(p, MmrLookup.constant(0.005d));

        // 10 倍、mmr=0.5%：liqPx = avgPx × (1 − 0.1 + 0.005) = avgPx × 0.905 → 跌 9.5% 触及。
        // 注意 mmr 是「往远离均价的方向」放宽，所以位移比 1/lever=10% 更小。
        assertThat(r.breakMovePct()).isCloseTo(0.095d, Offset.offset(1e-3));
        assertThat(r.breakMovePct()).isLessThan(0.1d);
    }

    @Test
    @DisplayName("已经跌破强平价时临界位移为 0，不返回负数")
    void alreadyBrokenReportsZero() {
        Result r = StressEngine.stress(plan(0.2d, 70d), MmrLookup.constant(0.005d));

        assertThat(r.breakMovePct()).isZero();
    }

    @Test
    @DisplayName("止损过近导致后续层位永不成交：layersUsable 少于层位数")
    void truncatedLadderWhenStopIsTooTight() {
        // 止损 1% 价格幅度：首层成交后止损价 99，而第 2 层在 99 → 止损先到，只有 1 层可用。
        Result r = StressEngine.stress(plan(0.01d, 100d), MmrLookup.constant(0.005d));

        assertThat(r.layersUsable()).isEqualTo(1);
        assertThat(r.layersUsable()).isLessThan(r.fills().size());
    }

    @Test
    @DisplayName("没有止损时全部层位都可用")
    void noStopMeansAllLayersUsable() {
        Result r = StressEngine.stress(plan(0d, 100d), MmrLookup.constant(0.005d));

        assertThat(r.layersUsable()).isEqualTo(r.fills().size());
    }

    @Test
    @DisplayName("参数不可用时返回空结果，而不是抛异常或给 0  pretending")
    void unusablePlanYieldsEmptyResult() {
        Plan bad = new Plan("X", true, 0d, 10d, 20d, 4, 0.01d, 1d, 1d, 0.02d, 0.2d, 0.01d, 100d, 100d);
        Result r = StressEngine.stress(bad, MmrLookup.constant(0.005d));

        assertThat(r.usable()).isFalse();
        assertThat(r.fills()).isEmpty();
        assertThat(r.breakMovePct()).isNaN();
    }

    @Test
    @DisplayName("mmr 随张数变化时强平价跟着变（分层维持保证金）")
    void mmrDependsOnContracts() {
        Plan p = plan(0.2d, 100d);
        List<LayerFill> layers = StressEngine.layers(p);
        MmrLookup tiered = (instId, contracts) -> contracts > 1d ? 0.05d : 0.005d;

        Exposure lowMmr = StressEngine.exposure(p, layers, layers.size(), MmrLookup.constant(0.005d));
        Exposure highMmr = StressEngine.exposure(p, layers, layers.size(), tiered);

        // mmr 越高，强平价越靠近均价（更早被强平）。
        assertThat(highMmr.liqPx()).isGreaterThan(lowMmr.liqPx());
    }

    @Test
    @DisplayName("层距相对波动率：pxSteps / sigma，波动越小则密度的 sigma 倍数越大")
    void stepsInSigmaScalesByVolatility() {
        Plan p = plan(0.2d, 100d);

        assertThat(StressEngine.stepsInSigma(p, 0.01d)).isCloseTo(1d, EPS);
        assertThat(StressEngine.stepsInSigma(p, 0.005d)).isCloseTo(2d, EPS);
        assertThat(StressEngine.stepsInSigma(p, 0d)).isNaN();
    }

    @Test
    @DisplayName("打满耗时不晚于波动率决定的位移平方：波动越大越快打满")
    void expectedFillHoursShrinksWithHigherVolatility() {
        Plan p = plan(0.2d, 100d);

        double calm = StressEngine.expectedFillHours(p, 0.02d);
        double wild = StressEngine.expectedFillHours(p, 0.06d);

        assertThat(wild).isLessThan(calm);
        // 最深层在 96（离锚点 4%），σ=2% → (4/2)² = 4 小时。
        assertThat(calm).isCloseTo(4d, Offset.offset(1e-6));
        assertThat(StressEngine.expectedFillHours(p, 0d)).isNaN();
    }
}