package com.okexalpha.domain;

import java.time.OffsetDateTime;

/** 影子订单（okx_shadow_order 一行：每次开/加/平动作与成交，纯本地记账，不发真实单）。 */
public record ShadowOrderRow(
        long id,
        Long strategyId,
        String instId,
        String side,
        String ordType,
        Double sz,
        Double px,
        Double notionalUsd,
        String status,
        String reason,
        Long signalTsMs,
        OffsetDateTime decidedAt,
        Long tradeId,
        String action,
        String source,
        Double feeUsd,
        Double fundingUsd,
        Double grossPnlUsd,
        Double realizedPnlUsd,
        String clientOrderId) {

    /** 兼容旧调用方（只传旧 12 个字段）。 */
    public ShadowOrderRow(long id, Long strategyId, String instId, String side, String ordType, Double sz, Double px,
            Double notionalUsd, String status, String reason, Long signalTsMs, OffsetDateTime decidedAt) {
        this(id, strategyId, instId, side, ordType, sz, px, notionalUsd, status, reason, signalTsMs, decidedAt,
                null, null, "SHADOW", null, null, null, null, null);
    }
}
