package com.okexalpha.domain;

import java.time.OffsetDateTime;

/** 组合快照（okx_portfolio_snapshot 一行）。 */
public record PortfolioSnapshotRow(
        long id,
        long tsMs,
        Double equityUsd,
        Double availableUsd,
        Integer positionCount,
        Double grossNotionalUsd,
        Double netNotionalUsd,
        Double unrealizedPnlUsd,
        OffsetDateTime createdAt,
        Double initialCapitalUsd,
        Double cashUsd,
        Double marginUsedUsd,
        Double realizedPnlUsd,
        Double feesUsd,
        Double fundingUsd,
        Double openEntryFeeUsd) {

    /** 兼容旧调用方（只传旧 9 个字段）。 */
    public PortfolioSnapshotRow(long id, long tsMs, Double equityUsd, Double availableUsd, Integer positionCount,
            Double grossNotionalUsd, Double netNotionalUsd, Double unrealizedPnlUsd, OffsetDateTime createdAt) {
        this(id, tsMs, equityUsd, availableUsd, positionCount, grossNotionalUsd, netNotionalUsd, unrealizedPnlUsd,
                createdAt, null, availableUsd, null, null, null, null, null);
    }
}
