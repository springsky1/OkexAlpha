package com.okexalpha.strategy.engine;

/**
 * 回测指标。
 *
 * @param returnPct       净收益率（相对<b>峰值已用保证金</b>，%，见方案 F6）
 * @param netPnlUsd       已实现净盈亏（美元，未平仓部分不计）
 * @param maxDrawdownPct  最大回撤（%）
 * @param calmar          returnPct / maxDrawdownPct
 * @param sharpe          按日收益算的年化夏普（无风险利率按 0）
 * @param winRate         胜率（%）
 * @param profitFactor    总盈利 / 总亏损（无亏损时为 null）
 * @param trades          成交笔数
 * @param liquidations    强平次数（>0 即高危）
 * @param avgHoldHours    平均持仓小时数
 * @param worstTradePct   最差单笔收益率（%，负数）
 * @param maxConsecutiveLosses 最长连续亏损笔数
 * @param peakMarginUsd   本段窗口内的峰值已用保证金（美元）——{@code returnPct} 的真实分母。
 *                        共享账户能否同时开出所有币，必须用它直接累加；以前用「净盈亏 / 收益率」反推，
 *                        收益率接近 0 时会被噪声放大成天文数字。
 * @param fundingPoints   本段窗口内的真实资金费结算点数量（数据来自 okx_funding_rate）
 * @param syntheticFunding true = 窗口内没有真实费率，资金费按 params.fundingPer8hPct 合成（结果偏乐观/偏悲观都无从判断）
 */
public record BacktestMetrics(
        double returnPct,
        double netPnlUsd,
        double maxDrawdownPct,
        double calmar,
        double sharpe,
        double winRate,
        Double profitFactor,
        int trades,
        int liquidations,
        double avgHoldHours,
        double worstTradePct,
        int maxConsecutiveLosses,
        double peakMarginUsd,
        int fundingPoints,
        boolean syntheticFunding) {

    public static BacktestMetrics empty() {
        return new BacktestMetrics(0d, 0d, 0d, 0d, 0d, 0d, null, 0, 0, 0d, 0d, 0, 0d, 0, true);
    }
}
