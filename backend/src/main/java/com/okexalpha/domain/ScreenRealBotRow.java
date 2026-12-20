package com.okexalpha.domain;

/** 选币信号触发的真实马丁开单尝试（okx_screen_real_bot）。 */
public record ScreenRealBotRow(
        long id, long signalId, Long snapshotId, String instId, String side, String status,
        String algoId, Long strategyId, Double initOrdAmt, Double safetyOrdAmt,
        Double investmentUsd, Double notionalUsd, String paramsJson, String bodyJson, String gateJson,
        String error, long createdAtMs, long updatedAtMs) {

    public static final String CLAIMED = "CLAIMED";
    public static final String CREATED = "CREATED";
    public static final String FAILED = "FAILED";

    public boolean active() {
        return CLAIMED.equals(status) || CREATED.equals(status);
    }
}
