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
 * @param outcome       结果分类（PROMOTED/NO_CANDIDATE/BLOCKED_BY_RISK/INTERRUPTED/ERROR/SKIPPED；旧行可空）
 * @param progressPercent 总体进度 0..100
 * @param progressStage 当前阶段（COARSE/REFINE/...）
 * @param progressDetail 进度快照 JSON（当前预设、批次进度、ETA 等）
 * @param updatedAt     最近一次进度更新时间（停滞判断用）
 */
public record AutopilotRunRow(long id, String trigger, String status, Long backtestRunId, Long strategyId,
        int shadowOpened, int realOpened, String detail, String note, String error, OffsetDateTime startedAt,
        OffsetDateTime finishedAt, String outcome, int progressPercent, String progressStage, String progressDetail,
        OffsetDateTime updatedAt) {

    /** 旧 12 参构造（无结构化进度字段），单测与旧调用方沿用。 */
    public AutopilotRunRow(long id, String trigger, String status, Long backtestRunId, Long strategyId,
            int shadowOpened, int realOpened, String detail, String note, String error, OffsetDateTime startedAt,
            OffsetDateTime finishedAt) {
        this(id, trigger, status, backtestRunId, strategyId, shadowOpened, realOpened, detail, note, error,
                startedAt, finishedAt, null, 0, null, null, startedAt);
    }
}
