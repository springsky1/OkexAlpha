package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 动作后冷却（G4）的边界。
 *
 * <p>这类纯时间算术最容易在两个地方出错：把「从未动作」当成「刚动作过」（于是这个币永远不再自动平仓），
 * 以及时钟回拨时算出负的已过时长（于是冷却被判成已结束，下一秒又平一次）。两条都在这里钉住。</p>
 */
class ActionCooldownTest {

    private static final long MINUTE = 60_000L;
    private static final long NOW = 1_700_000_000_000L;

    @Test
    @DisplayName("从未动作过：不冷却")
    void neverActedIsNotCooling() {
        assertThat(ActionCooldown.active(0L, NOW, 30 * MINUTE)).isFalse();
        assertThat(ActionCooldown.active(-1L, NOW, 30 * MINUTE)).isFalse();
        assertThat(ActionCooldown.untilMs(0L, 30 * MINUTE)).isZero();
    }

    @Test
    @DisplayName("窗口内冷却，窗口外放行")
    void insideWindowCoolsOutsidePasses() {
        long acted = NOW - 10 * MINUTE;
        assertThat(ActionCooldown.active(acted, NOW, 30 * MINUTE)).isTrue();
        assertThat(ActionCooldown.active(NOW - 30 * MINUTE, NOW, 30 * MINUTE)).isFalse();
        assertThat(ActionCooldown.active(NOW - 31 * MINUTE, NOW, 30 * MINUTE)).isFalse();
    }

    @Test
    @DisplayName("冷却时长 <= 0 等于关掉冷却")
    void nonPositiveCooldownDisables() {
        long acted = NOW - MINUTE;
        assertThat(ActionCooldown.active(acted, NOW, 0L)).isFalse();
        assertThat(ActionCooldown.active(acted, NOW, -5L)).isFalse();
        assertThat(ActionCooldown.untilMs(acted, 0L)).isZero();
    }

    @Test
    @DisplayName("时钟回拨按「刚动作过」处理，宁可不动手")
    void clockSkewFailsSafe() {
        // 动作时刻在未来（回拨了 5 分钟）：既不能当成「已过期」而重复动手
        long future = NOW + 5 * MINUTE;
        assertThat(ActionCooldown.active(future, NOW, 30 * MINUTE)).isTrue();
    }

    @Test
    @DisplayName("解除时刻 = 动作时刻 + 窗口")
    void untilAddsWindow() {
        long acted = NOW - 5 * MINUTE;
        assertThat(ActionCooldown.untilMs(acted, 30 * MINUTE)).isEqualTo(acted + 30 * MINUTE);
    }
}