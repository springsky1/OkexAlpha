package com.okexalpha.domain;

import java.time.OffsetDateTime;

/** 影子单账户账本（okx_shadow_account 单行 id=1）。 */
public record ShadowAccountRow(
        int id,
        long epoch,
        double initialCapitalUsd,
        double cashUsd,
        double realizedPnlUsd,
        double feesUsd,
        double fundingUsd,
        OffsetDateTime startedAt,
        OffsetDateTime updatedAt) {
}
