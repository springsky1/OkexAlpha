package com.okexalpha.domain;

import java.time.OffsetDateTime;

/** 影子持仓（okx_shadow_position 一行，本地账本；一笔 OPEN/CLOSED 即一个交易回合）。 */
public record ShadowPositionRow(
        long id,
        Long strategyId,
        String instId,
        String side,
        double sz,
        Double entryPx,
        Double markPx,
        Double notionalUsd,
        Double unrealizedPnl,
        Double leverage,
        Double liqPx,
        Double marginUsd,
        String status,
        OffsetDateTime openedAt,
        OffsetDateTime updatedAt,
        OffsetDateTime closedAt,
        String ownerKey,
        Double exitPx,
        Double realizedPnlUsd,
        Double grossPnlUsd,
        Double feeUsd,
        Double fundingUsd,
        String closeReason,
        Integer layersCount,
        OffsetDateTime reentryBlockedUntil) {

    /** 兼容旧调用方（只传旧 16 个字段）。 */
    public ShadowPositionRow(long id, Long strategyId, String instId, String side, double sz, Double entryPx,
            Double markPx, Double notionalUsd, Double unrealizedPnl, Double leverage, Double liqPx, Double marginUsd,
            String status, OffsetDateTime openedAt, OffsetDateTime updatedAt, OffsetDateTime closedAt) {
        this(id, strategyId, instId, side, sz, entryPx, markPx, notionalUsd, unrealizedPnl, leverage, liqPx, marginUsd,
                status, openedAt, updatedAt, closedAt,
                strategyId == null ? "manual" : "strategy:" + strategyId,
                null, null, null, null, null, null, 0, null);
    }
}
