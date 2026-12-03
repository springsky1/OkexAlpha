package com.okexalpha.service.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 样本外（OOS）样本有效性：单个币的 OOS 是否够长，以及整批的 OOS 覆盖率。
 *
 * <p>背景是 run 962 的实测：40 个币里有 38 个在 cut 之后根本没有 K 线，旧代码只要
 * {@code outOfSample.size() >= 2} 就把它记进 OOS 分母，于是整批被判成 REJECT——
 * 被否掉的是币池的数据完整性，不是策略。这里的判据把「数据不够」和「策略不行」分开。</p>
 */
class BacktestOosCoverageTest {

    @Test
    @DisplayName("样本外根数低于绝对下限时不可用（cut 之后断档的币）")
    void tooFewOosBarsIsUnusable() {
        assertThat(BacktestService.oosSampleUsable(2, 10_000)).isFalse();
        assertThat(BacktestService.oosSampleUsable(99, 100)).isFalse();
        assertThat(BacktestService.oosSampleUsable(100, 500)).isTrue();
    }

    @Test
    @DisplayName("样本外根数只有样本内的极小比例时不可用（中间有洞、只剩尾巴）")
    void tinyOosToIsRatioIsUnusable() {
        // IS 10_000 根、OOS 只有 1_000 根 = 10%，低于 MIN_OOS_BAR_RATIO=0.2
        assertThat(BacktestService.oosSampleUsable(1_000, 10_000)).isFalse();
        // 数据完整时 OOS 约占 30%（窗口 7:3），远高于 20% 阈值
        assertThat(BacktestService.oosSampleUsable(3_000, 7_000)).isTrue();
    }

    @Test
    @DisplayName("样本内根数未知（<=0）时只看绝对下限")
    void unknownIsBarsOnlyChecksAbsoluteFloor() {
        assertThat(BacktestService.oosSampleUsable(100, 0)).isTrue();
        assertThat(BacktestService.oosSampleUsable(99, 0)).isFalse();
    }

    @Test
    @DisplayName("整批 OOS 覆盖率低于 50% 时判数据不足")
    void lowCoverageIsInsufficient() {
        // run 962 的实况：40 个币里只有 2 个真的跑到了样本外
        assertThat(BacktestService.oosCoverageInsufficient(2, 38, 40)).isTrue();
        // run 960 的实况：20 个币全部有样本外
        assertThat(BacktestService.oosCoverageInsufficient(20, 0, 20)).isFalse();
        // 正好 50% 不算不足（边界取下界包含）
        assertThat(BacktestService.oosCoverageInsufficient(20, 20, 40)).isFalse();
        assertThat(BacktestService.oosCoverageInsufficient(19, 21, 40)).isTrue();
    }

    @Test
    @DisplayName("一个币都没进 OOS 统计时必然数据不足")
    void noOosSamplesAtAllIsInsufficient() {
        assertThat(BacktestService.oosCoverageInsufficient(0, 0, 40)).isTrue();
        assertThat(BacktestService.oosCoverageInsufficient(0, 40, 40)).isTrue();
        assertThat(BacktestService.oosCoverageInsufficient(0, 0, 0)).isTrue();
    }
}