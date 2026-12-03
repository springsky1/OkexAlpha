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
    @DisplayName("样本内为正 + 小幅 OOS 亏损但跑赢买入持有（OOS > -10% 地板）→ CANDIDATE")
    void beatsHoldWithinFloorIsCandidate() {
        assertThat(BacktestService.verdictFor(214, 3d, -5d, 60, 12d, 0, 20d, 8d)).isEqualTo("CANDIDATE");
        // OOS 亏损越过 -10% 地板：超额再多也不进候选，避免把亏损包装成 alpha。
        assertThat(BacktestService.verdictFor(214, 3d, -15d, 60, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
    }

    @Test
    @DisplayName("样本内亏损即使跑赢买入持有 → REJECT（beatsHold 不再放行样本内亏损的组合）")
    void beatsHoldRequiresInSampleProfit() {
        // 旧口径 isReturn > -10 会放行；实测 run 952 的 rank 7..10 全是这种组合（平均 IS −3.94%）
        assertThat(BacktestService.verdictFor(214, -3d, -5d, 60, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
        // 样本外真赚、样本内亏，仍然走 profitable 判定 → REJECT
        assertThat(BacktestService.verdictFor(214, -3d, 25d, 60, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
        // 边界：样本内恰好为 0 不算赚
        assertThat(BacktestService.verdictFor(214, 0d, -5d, 60, 12d, 0, 20d, 8d)).isEqualTo("REJECT");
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
    @Test
    @DisplayName("样本外成交笔数远少于样本内 → REJECT（样本外没真的跑起来就不算验证过）")
    void thinOutOfSampleRejects() {
        // 实测 run 961 唯一候选：IS 2961 笔、OOS 267 笔（比值 0.09），"OOS 为正"是极少数币的运气
        assertThat(BacktestService.verdictFor(2961, 1.54d, 3.68d, 267, 6.64d, 0, 29.24d, 1.0d, 0d, 0d, 40, 1.54d))
                .isEqualTo("REJECT");
        // 同样的绝对笔数与收益，OOS 占比正常（≈0.45）→ 放行（第 12 参是预算口径收益，要过 Calmar）
        assertThat(BacktestService.verdictFor(600, 5d, 3.68d, 267, 6.64d, 0, 29.24d, 1.0d, 0d, 0d, 40, 5d))
                .isEqualTo("CANDIDATE");
        // 样本内没成交时比值无意义，交给 MIN_TRADES 那条闸
        assertThat(BacktestService.verdictFor(0, 1.54d, 3.68d, 267, 6.64d, 0, 29.24d, 1.0d, 0d, 0d, 40, 1.54d))
                .isEqualTo("INSUFFICIENT");
    }

    @Test
    @DisplayName("强平闸门按覆盖币数放宽：0 币沿用零容忍，20 币允许 1 次，500 币封顶 5 次")
    void liquidationAllowanceScalesWithCoinCount() {
        // 未给覆盖信息（旧 8 参调用）→ 仍然零容忍
        assertThat(BacktestService.allowedLiquidations(0)).isZero();
        assertThat(BacktestService.allowedLiquidations(20)).isEqualTo(1);
        assertThat(BacktestService.allowedLiquidations(118)).isEqualTo(5);
        assertThat(BacktestService.allowedLiquidations(500)).isEqualTo(5);
        // 一次强平在 500 币批次里是正常损耗；5 次以上仍判不合格
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 5, 20d, 8d, 0d, 0d, 500))
                .isEqualTo("CANDIDATE");
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 6, 20d, 8d, 0d, 0d, 500))
                .isEqualTo("REJECT");
        // 20 币批次只允许 1 次：第 2 次就必须拒绝
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 1, 20d, 8d, 0d, 0d, 20))
                .isEqualTo("CANDIDATE");
        assertThat(BacktestService.verdictFor(214, 120d, 30d, 60, 12d, 2, 20d, 8d, 0d, 0d, 20))
                .isEqualTo("REJECT");
    }

    @Test
    @DisplayName("每币预算收益只有回撤的零头 → REJECT（贴着 40% 回撤上限的组合不算候选）")
    void trivialReturnAgainstDrawdownRejects() {
        // 实测 run 953/954 唯一幸存者：样本内 +0.46%、最大回撤 39.02%（Calmar ≈ 0.01）
        // 第 12 参是「每币预算口径」的样本内收益：分母与回撤同源（都相对该币分到的预算），
        // 旧实现拿「相对峰值已用保证金」的收益去除「相对每币预算」的回撤，两个分母混用。
        assertThat(BacktestService.verdictFor(214, 0.46d, 8.76d, 60, 13.26d, 0, 39.02d, 21.57d, 0d, 0d, 20, 0.46d))
                .isEqualTo("REJECT");
        // 同样的回撤、预算收益达到回撤的 10% 以上 → 放行
        assertThat(BacktestService.verdictFor(214, 5d, 8.76d, 60, 13.26d, 0, 39.02d, 21.57d, 0d, 0d, 20, 5d))
                .isEqualTo("CANDIDATE");
        // 没有回撤时不做除法（避免 0 分母把正常候选判死）
        assertThat(BacktestService.verdictFor(214, 3d, 8d, 60, 0d, 0, 0d, 21d, 0d, 0d, 20, 3d))
                .isEqualTo("CANDIDATE");
        // 混口径会骗人：returnPct 高但预算口径接近 0（超配把分母放大）→ 必须拒绝
        assertThat(BacktestService.verdictFor(214, 15d, 8d, 60, 13d, 0, 39.02d, 21.57d, 0d, 0d, 120, 0.9d))
                .isEqualTo("REJECT");
    }

    @Test
    @DisplayName("排序分计入样本内收益：IS 巨亏的组合不能再靠 OOS 侥幸翻正霸榜")
    void scorePenalisesInSampleLoss() {
        // 实测过的翻车组合：IS −154%、OOS +39.87%、回撤 7.84%、强平 5 次
        double legacy = BacktestService.scoreOf(39.87d, 0d, 7.84d, 5);
        double withInSample = BacktestService.scoreOf(39.87d, 0d, 7.84d, 5, -154d);
        assertThat(withInSample).isLessThan(legacy);
        // IS 项封顶 ±50，权重 0.3：极端亏损最多扣 30 分
        assertThat(BacktestService.scoreOf(10d, 0d, 0d, 0, -1000d)).isEqualTo(10d - 30d);
        assertThat(BacktestService.scoreOf(10d, 0d, 0d, 0, 1000d)).isEqualTo(10d + 15d);
        // IS 为正时加分，排名才与「两段都赚」的判定同向
        assertThat(BacktestService.scoreOf(10d, 0d, 0d, 0, 20d)).isGreaterThan(BacktestService.scoreOf(10d, 0d, 0d, 0));
    }

    @Test
    @DisplayName("排序分组：CANDIDATE 永远排在 REJECT 之前，数据不足的垫底")
    void candidateOutranksRejectInSortOrder() {
        assertThat(BacktestService.verdictRank("CANDIDATE")).isGreaterThan(BacktestService.verdictRank("REJECT"));
        assertThat(BacktestService.verdictRank("REJECT")).isGreaterThan(BacktestService.verdictRank("INSUFFICIENT"));
        assertThat(BacktestService.verdictRank(null)).isZero();
    }
}

