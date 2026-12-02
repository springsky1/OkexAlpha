package com.okexalpha.domain;

/**
 * 一轮筛选的快照（okx_screen_snapshot 的一行）。
 *
 * <p>存的是「这一轮用什么标准和什么参数扫的池子」，而不是结果本身——
 * 结果在 {@link ScreenRow} 里。权重与参数都按 JSON 原样保留，
 * 因为配置改了以后旧快照必须还能解释自己的分数。</p>
 *
 * @param id             主键，未落库时可为 0
 * @param runId          本轮运行的标识，同一次运行的补偿写共用
 * @param createdAtMs    判定时刻（毫秒），复盘以它为准
 * @param universeSize   扫到的候选池大小
 * @param passedCount    通过硬过滤的数量
 * @param rejectedCount  被硬过滤拦下的数量
 * @param weightsJson    打分权重快照（jsonb 文本）
 * @param paramsJson     硬过滤阈值快照（jsonb 文本）
 */
public record ScreenSnapshotRow(
        long id,
        String runId,
        long createdAtMs,
        int universeSize,
        int passedCount,
        int rejectedCount,
        String weightsJson,
        String paramsJson) {
}