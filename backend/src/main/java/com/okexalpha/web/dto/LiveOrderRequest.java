package com.okexalpha.web.dto;

/**
 * 实盘下单请求（阶段 C / P4）。
 *
 * <p>只有 {@link com.okexalpha.service.strategy.live.TradingGate} 全部通过才会真正提交；
 * REAL 模式还要求 {@code confirm="CONFIRM-REAL-TRADING"} 作为二次确认。</p>
 *
 * @param instId   合约，如 BTC-USDT-SWAP
 * @param side     buy / sell
 * @param posSide  持仓方向 long / short（双向持仓模式 long_short_mode 下 OKX 必填；净持仓模式留空）
 * @param sz       张数（按合约面值，不是 USD）
 * @param ordType  market / limit（默认 market）
 * @param px       限价单价格（market 忽略）
 * @param tdMode   isolated / cross（默认 isolated）
 * @param reduceOnly 是否只减仓
 * @param confirm  实盘二次确认口令
 * @param leverage 该笔订单使用的杠杆（决定占用的保证金 = sz×面值×价÷leverage；留空按 1 倍，只会更保守）
 */
public record LiveOrderRequest(String instId, String side, String posSide, Double sz, String ordType, Double px,
        String tdMode, Boolean reduceOnly, String confirm, Double leverage) {
}
