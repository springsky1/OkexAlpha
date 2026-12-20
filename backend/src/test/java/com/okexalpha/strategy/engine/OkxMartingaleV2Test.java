package com.okexalpha.strategy.engine;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OkxMartingaleV2Test {

    @Test
    @DisplayName("首单独立计数，安全单按首单锚点输出等差价格")
    void firstOrderIsSeparateAndSafetyOrdersUseFirstEntryAnchor() {
        OkxMartingaleV2.Preview preview = OkxMartingaleV2.preview(new OkxMartingaleV2.Spec(
                100d, true, 1d, 1d, 3, 0.02d, 1.5d, 0.01d, 0.01d));

        assertThat(preview.orders()).hasSize(4);
        assertThat(preview.orders().get(0).initial()).isTrue();
        assertThat(preview.orders().get(0).price()).isEqualTo(100d);
        assertThat(preview.orders().get(1).price()).isEqualTo(99d);
        assertThat(preview.orders().get(2).price()).isEqualTo(98d);
        assertThat(preview.orders().get(3).price()).isEqualTo(97d);
        assertThat(preview.safetyOrderCount()).isEqualTo(3);
        assertThat(preview.calibration()).isEqualTo("CALIBRATED");
    }

    @Test
    @DisplayName("间距倍率大于一使用锚点累计情景并标记未校准")
    void multipliedSpacingIsAnExplicitScenario() {
        OkxMartingaleV2.Preview preview = OkxMartingaleV2.preview(new OkxMartingaleV2.Spec(
                100d, true, 1d, 2d, 3, 0.01d, 1d, 0.01d, 0.01d));

        assertThat(preview.orders()).extracting(OkxMartingaleV2.Order::price)
                .containsExactly(100d, 99d, 97d, 93d);
        assertThat(preview.calibration()).isEqualTo("UNCALIBRATED_SCENARIO");
    }

    @Test
    @DisplayName("安全单数量按平台最小张数和步长向上取整")
    void quantitiesRespectExchangeLotSpec() {
        OkxMartingaleV2.Preview preview = OkxMartingaleV2.preview(new OkxMartingaleV2.Spec(
                100d, false, 1d, 1d, 3, 0.015d, 1.5d, 0.01d, 0.01d));

        assertThat(preview.orders()).extracting(OkxMartingaleV2.Order::quantity)
                .containsExactly(0.02d, 0.03d, 0.04d, 0.06d);
        assertThat(preview.orders()).extracting(OkxMartingaleV2.Order::initial)
                .containsExactly(true, false, false, false);
    }
}
