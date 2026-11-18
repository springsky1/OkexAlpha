package com.okexalpha.domain;

import java.time.OffsetDateTime;

/**
 * 自动寻优执行记录（okx_autopilot_run 一行）。
 *
 * @param id            记录 id
 * @param trigger       SCHEDULE（到期自动）/ MANUAL（页面立即运行）
 * @param status        RUNNING / DONE / FAILED / SKIPPED
 * @param backtestRunId 触发的回测批次 id（跳过时为空）
 * @param strategyId    提升出的策略 id（未提升为空）
 * @param shadowOpened  本次影子开仓数
 * @param realOpened    本次真实开仓数
 * @param detail        过程明细 JSON（候选、门禁、逐笔真实单）
 * @param note          备注（如"无 CANDIDATE 结果，未提升"）
 * @param error         失败原因（status=FAILED 时）
 * @param startedAt     开始时间
 * @param finishedAt    结束时间
 */
public record AutopilotRunRow(long id, String trigger, String status, Long backtestRunId, Long strategyId,
        int shadowOpened, int realOpened, String detail, String note, String error, OffsetDateTime startedAt,
        OffsetDateTime finishedAt) {
}
