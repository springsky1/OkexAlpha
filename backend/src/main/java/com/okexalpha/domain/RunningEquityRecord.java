package com.okexalpha.domain;

/**
 * 运行中订单的一个权益采样点（okx_running_equity 一行）。
 *
 * <p>这是一个<b>纯观测</b>对象：它由 RunningEquitySampler 从三类实时数据源读出来落库，
 * 不参与任何盈亏计算。金额与比率全部可空——取不到就是 null（例如官方接口抖动时拿不到 pnl），
 * 不能猜一个 0，否则曲线会在数据源降级时假装「刚好不赚不亏」。</p>
 *
 * @param itemKind        PERP / MARTINGALE / SHADOW（大写，与表口径一致）
 * @param itemKey         与接口 key 字段一致：instId|posSide / algoId / strategy-&lt;id&gt;
 * @param tsMs            采样时刻（epoch 毫秒），同键同毫秒只落一行
 * @param equityUsd       权益 = investedUsd + totalPnlUsd（任一 null 则 null）
 * @param investedUsd     本金（持仓口径取 margin，马丁取 investmentUsd，影子取 centerView 的 investedUsd）
 * @param realizedPnlUsd  已实现盈亏（持仓口径没有这个概念，恒为 null）
 * @param unrealizedPnlUsd 浮动盈亏
 * @param totalPnlUsd     已实现 + 浮动
 * @param returnPct       收益率（investedUsd &gt; 0 才算，否则 null）
 */
public record RunningEquityRecord(
        String itemKind,
        String itemKey,
        long tsMs,
        Double equityUsd,
        Double investedUsd,
        Double realizedPnlUsd,
        Double unrealizedPnlUsd,
        Double totalPnlUsd,
        Double returnPct) {

    public static final String KIND_PERP = "PERP";
    public static final String KIND_MARTINGALE = "MARTINGALE";
    public static final String KIND_SHADOW = "SHADOW";

    /** 接口口径的小写 kind（PERP → perp）。 */
    public String apiKind() {
        return itemKind == null ? null : itemKind.toLowerCase(java.util.Locale.ROOT);
    }
}