package com.okexalpha.strategy.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 参数指纹：同一套进出逻辑必须折成同一个键，否则影子池去重形同虚设。
 */
class ParamFingerprintTest {

    private static StrategyParams params(double layerStepPct, double accountCapitalUsd) {
        return new StrategyParams("short", 2d, 1, 2, layerStepPct, 1.5d, 2d, 10d, 48, 0.0005d, 0.0002d, 0.01d, 2d,
                accountCapitalUsd);
    }

    @Test
    @DisplayName("同参策略指纹相同（策略 id 不参与）")
    void sameParamsSameFingerprint() {
        assertThat(ParamFingerprint.of(params(5d, 800d))).isEqualTo(ParamFingerprint.of(params(5d, 800d)));
    }

    @Test
    @DisplayName("资金额度不参与指纹：换权益额度仍是同一套交易逻辑")
    void capitalDoesNotAffectFingerprint() {
        assertThat(ParamFingerprint.of(params(5d, 800d))).isEqualTo(ParamFingerprint.of(params(5d, 63d)));
    }

    @Test
    @DisplayName("层距等差一个档位就是不同指纹")
    void layerStepChangesFingerprint() {
        assertThat(ParamFingerprint.of(params(5d, 800d))).isNotEqualTo(ParamFingerprint.of(params(3d, 800d)));
    }

    @Test
    @DisplayName("方向不同则指纹不同（同币多空是两份独立样本）")
    void sideChangesFingerprint() {
        StrategyParams longSide = new StrategyParams("long", 2d, 1, 2, 5d, 1.5d, 2d, 10d, 48, 0.0005d, 0.0002d, 0.01d,
                2d, 800d);
        assertThat(ParamFingerprint.of(longSide)).isNotEqualTo(ParamFingerprint.of(params(5d, 800d)));
    }

    @Test
    @DisplayName("参数缺失返回 null：调用方按「不去重」处理")
    void nullParamsYieldNull() {
        assertThat(ParamFingerprint.of(null)).isNull();
    }

    @Test
    @DisplayName("指纹是 16 位十六进制，可安全入索引")
    void fingerprintIsShortHex() {
        assertThat(ParamFingerprint.of(params(5d, 800d))).matches("[0-9a-f]{16}");
    }
}