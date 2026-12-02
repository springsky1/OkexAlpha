package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 层距自适应：固定层距对 BTC 太疏、对小币太密，这里锁住两种极端都被夹回可用区间。
 */
class LayerStepPolicyTest {

    @Test
    @DisplayName("low-volatility coin keeps layers reachable but not too dense")
    void btcStepIsTwoSigma() {
        // BTC 1h 波动约 0.45% → 2 倍 = 0.9%，仍在 [0.8, 6]
        LayerStepPolicy.Decision d = LayerStepPolicy.decide(0.45d, 3d, 25d, 5, 5);
        assertThat(d.stepPct()).isEqualTo(0.9d);
        assertThat(d.source()).isEqualTo(LayerStepPolicy.SOURCE_SIGMA);
        assertThat(d.stepsInSigma()).isEqualTo(2.0d);
        assertThat(d.configuredStepPct()).isEqualTo(3d);
    }

    @Test
    @DisplayName("小币层距被上限 6% 夹住：不再几小时打满全部层位")
    void volatileCoinIsCapped() {
        LayerStepPolicy.Decision d = LayerStepPolicy.decide(3.0d, 3d, 25d, 5, 5);
        assertThat(d.stepPct()).isEqualTo(LayerStepPolicy.MAX_STEP_PCT);
        assertThat(d.source()).isEqualTo(LayerStepPolicy.SOURCE_SIGMA);
    }

    @Test
    @DisplayName("极低波动被下限 0.8% 夹住：层位不至于密到被手续费吃掉")
    void quietCoinIsFloored() {
        LayerStepPolicy.Decision d = LayerStepPolicy.decide(0.1d, 3d, 25d, 5, 5);
        assertThat(d.stepPct()).isEqualTo(LayerStepPolicy.MIN_STEP_PCT);
    }

    @Test
    @DisplayName("sigma 不可用时沿用配置值并标注来源")
    void missingSigmaFallsBackToConfig() {
        LayerStepPolicy.Decision d = LayerStepPolicy.decide(null, 3d, 25d, 5, 5);
        assertThat(d.stepPct()).isEqualTo(3d);
        assertThat(d.source()).isEqualTo(LayerStepPolicy.SOURCE_CONFIG);
        assertThat(d.sigma1hPct()).isNull();
        assertThat(d.stepsInSigma()).isNull();
    }

    @Test
    @DisplayName("sigma 为 0 或非有限值都按不可用处理")
    void zeroOrInfiniteSigmaIsUnusable() {
        assertThat(LayerStepPolicy.decide(0d, 3d, 25d, 5, 5).source()).isEqualTo(LayerStepPolicy.SOURCE_CONFIG);
        assertThat(LayerStepPolicy.decide(Double.NaN, 3d, 25d, 5, 5).source())
                .isEqualTo(LayerStepPolicy.SOURCE_CONFIG);
    }

    @Test
    @DisplayName("止损价格幅度小于层距时告警：第一次加仓永远等不到")
    void stopTighterThanStepIsWarned() {
        // 止损 20% / 杠杆 1 = 价格幅度 20%；层距 6% → 覆盖 4 层，maxLayers 5 → 也告警
        LayerStepPolicy.Decision d = LayerStepPolicy.decide(3d, 3d, 20d, 1, 5);
        assertThat(d.warnings()).anyMatch(w -> w.contains("只覆盖"));
        // 层距 25% 已超上限，用杠杆把止损幅度压到层距以下
        LayerStepPolicy.Decision tight = LayerStepPolicy.decide(null, 3d, 10d, 10, 5);
        assertThat(tight.warnings()).anyMatch(w -> w.contains("小于加仓层距"));
    }

    @Test
    @DisplayName("单层机器人不产生覆盖告警")
    void singleLayerHasNoWarning() {
        assertThat(LayerStepPolicy.decide(1d, 3d, 10d, 1, 1).warnings()).isEmpty();
    }

    @Test
    @DisplayName("配置值非法时用下限兜底，不把 0 层距写进官方字段")
    void invalidConfiguredStepIsFloored() {
        assertThat(LayerStepPolicy.decide(null, 0d, 25d, 5, 5).stepPct()).isEqualTo(LayerStepPolicy.MIN_STEP_PCT);
    }
}