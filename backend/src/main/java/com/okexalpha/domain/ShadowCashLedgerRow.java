package com.okexalpha.domain;

import java.time.OffsetDateTime;

/** 影子资金流水（okx_shadow_cash_ledger 一行）。 */
public record ShadowCashLedgerRow(
        long id,
        long tsMs,
        String entryType,
        double amountUsd,
        double balanceAfterUsd,
        Long tradeId,
        Long orderId,
        String note,
        OffsetDateTime createdAt) {
}
