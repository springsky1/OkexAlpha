package com.okexalpha.service.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 推荐闸门：只有「跑赢同期买入持有 + IS/OOS 回撤都可接受」的组合才配进影子。
 *
 * <p>线上事故背景：result 70 在样本内 BTC 从 64088 涨到 85681（+33%~+62%）、样本外全线下跌
 * 11%~25% 的行情里，报出 IS +440%、OOS +535%，回撤 40.4%，却因为旧规则只卡 OOS 回撤与强平，
 * 被排到 rank 1 当成候选策略推上影子。</p>
 */
class BacktestVerdictTest {

    @Test
    @DisplayName("全条件满足 → CANDIDATE")
    void allConditionsPass() {
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 0, 20d, 8d)).isEqualTo("CANDIDATE");
    }

    @Test
    @DisplayName("样本内回撤 40.4% → REJECT（旧规则只看 OOS 回撤）")
    void inSampleDrawdownGateRejects() {
        assertThat(BacktestService.verdictFor(214, 440d, 535d, 60, 12d, 0, 40.4d, 800d)).isEqualTo("REJECT");
    }

    @Test
    @DisplayName("两段收益均为正 → CANDIDATE，哪怕没跑赢买入持有（绝对盈利本身成立）")
    void profitableWithoutExcessIsCandidate() {
        // 新规则把「真赚」和「跑赢 beta」拆成两条并列通路：120%/30% 的双正收益靠 profitable 独立过关。
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 0, 20d, 0d)).isEqualTo("CANDIDATE");
    }

    @Test
    @DisplayName("两段都亏且没跑赢买入持有 → REJECT")
    void lossWithoutExcessRejects() {
        assertThat(BacktestService.verdictFor(214, 120d, -5d, 60, 12d, 0, 20d, -15d)).isEqualTo("REJECT");
    }

    @Test
    @DisplayName("小幅亏损但两段都跑赢买入持有（OOS > -10% 地板）→ CANDIDATE")
    void beatsHoldWithinFloorIsCandidate() {
        assertThat(BacktestService.verdictFor(214, -3d, -5d, 60, 12d, 0, 20d, 8d)).isEqualTo("CANDIDATE");
        // OOS 亏损越过 -10% 地板：超额再多也不进候选，避免把亏损包装成 alpha。
        assertThat(BacktestService.verdictFor(214, -3d, -15d, 60, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
    }

    @Test
    @DisplayName("排序分：强平重罚、OOS 收益封顶 50%、OOS 回撤计负")
    void scorePutsOutOfSampleFirst() {
        // 50 + 0 − 0 − 0（收益封顶）
        assertThat(BacktestService.scoreOf(80d, 0d, 0d, 0)).isEqualTo(50d);
        // 10 + 0.3×5 − 0.5×8 − 0
        assertThat(BacktestService.scoreOf(10d, 5d, 8d, 0)).isEqualTo(10d + 1.5d - 4d);
        // 两次强平扣 4 分，与 4% OOS 收益同价——一天几十次强平的组合不可能靠收益补回来
        assertThat(BacktestService.scoreOf(10d, 0d, 0d, 2)).isEqualTo(6d);
        // 强平惩罚封顶 5 次（第 6 次不再加罚）
        assertThat(BacktestService.scoreOf(10d, 0d, 0d, 9)).isEqualTo(10d - 10d);
    }

    @Test
    @DisplayName("成交太少 → INSUFFICIENT（先于其它判断）")
    void tooFewTradesIsInsufficient() {
        assertThat(BacktestService.verdictFor(9, 120d, 30d, 60, 12d, 0, 20d, 8d)).isEqualTo("INSUFFICIENT");
    }

    @Test
    @DisplayName("组合峰值保证金超出账户权益 95% → REJECT（单币看着都够、加起来开不出来）")
    void portfolioMarginGateRejects() {
        // 权益 1000U → 上限 950U；组合峰值 3216U（SOL 8 层）远超
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 0, 20d, 8d, 3216d, 1000d))
                .isEqualTo("REJECT");
        // 峰值 900U 仍在 950U 以内 → 放行
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 0, 20d, 8d, 900d, 1000d))
                .isEqualTo("CANDIDATE");
        // 账户权益未知（0）→ 不做组合判定，保持旧行为
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 0, 20d, 8d, 3216d, 0d))
                .isEqualTo("CANDIDATE");
    }

    @Test
    @DisplayName("OOS 成交不足 / 有强平 / OOS 回撤过大 → REJECT")
    void otherGatesStillApply() {
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 29, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 1, 20d, 8d)).isEqualTo("REJECT");
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 25d, 0, 20d, 8d)).isEqualTo("REJECT");
    }
}
