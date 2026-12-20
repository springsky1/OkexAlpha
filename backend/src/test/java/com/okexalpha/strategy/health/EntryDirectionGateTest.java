package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EntryDirectionGateTest {

    /** 造一根 1H K 线：收盘价 = 给定值，high/low 各外扩 0.2%。 */
    private static EntryDirectionGate.Bar bar(double close) {
        return new EntryDirectionGate.Bar(close * 1.002d, close * 0.998d, close);
    }

    private static List<EntryDirectionGate.Bar> series(double from, double to, int n) {
        List<EntryDirectionGate.Bar> bars = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            bars.add(bar(from + (to - from) * i / (double) (n - 1)));
        }
        return bars;
    }

    @Test
    @DisplayName("样本不足时 fail-closed 并说明原因")
    void rejectsWhenSampleTooShort() {
        EntryDirectionGate.Decision d = EntryDirectionGate.decide("short", series(100d, 100d, 10));
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("样本不足");
    }

    @Test
    @DisplayName("单边下跌 32% 之后不再追空（12-06 亏损单的形态）")
    void rejectsShortAfterCrash() {
        List<EntryDirectionGate.Bar> bars = series(60000d, 40800d, 72);
        EntryDirectionGate.Decision d = EntryDirectionGate.decide("short", bars);
        assertThat(d.allowed()).isFalse();
        assertThat(d.driftPct()).isGreaterThan(15d);
        assertThat(d.reason()).contains("不做追空");
    }

    @Test
    @DisplayName("下跌 8% 且价格在 24h 均线下方：允许做空")
    void allowsShortWhenTrendIntact() {
        List<EntryDirectionGate.Bar> bars = series(100d, 92d, 72);
        EntryDirectionGate.Decision d = EntryDirectionGate.decide("short", bars);
        assertThat(d.allowed()).isTrue();
        assertThat(d.driftPct()).isBetween(7d, 9d);
    }

    @Test
    @DisplayName("价格已反弹到 24h 均线上方：不做空")
    void rejectsShortWhenPriceReboundedAboveSma() {
        List<EntryDirectionGate.Bar> bars = new ArrayList<>(series(100d, 90d, 71));
        bars.add(bar(95d));
        EntryDirectionGate.Decision d = EntryDirectionGate.decide("short", bars);
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("不做空");
    }

    @Test
    @DisplayName("做多镜像：已涨 20% 不追多，跌 5% 且价格在均线上方允许")
    void longSideIsMirrored() {
        assertThat(EntryDirectionGate.decide("long", series(100d, 120d, 72)).allowed()).isFalse();
        assertThat(EntryDirectionGate.decide("long", series(100d, 95d, 72)).allowed()).isFalse();
        List<EntryDirectionGate.Bar> rebound = new ArrayList<>(series(100d, 90d, 71));
        rebound.add(bar(93d));
        EntryDirectionGate.Decision d = EntryDirectionGate.decide("long", rebound);
        assertThat(d.allowed()).isTrue();
    }
}
