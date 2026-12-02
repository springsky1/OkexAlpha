package com.okexalpha.domain;

/**
 * 入场信号（okx_entry_signal 的一行）。
 *
 * <p>信号是「建议」，开单是另一件事：首版只把通过筛选的 Top-N 记成 PENDING，
 * 由人决定要不要采纳；采纳后才写影子持仓并把状态推到 TAKEN。
 * 因此状态机只有四条合法路径：PENDING → TAKEN / EXPIRED / REJECTED，
 * 已终结的状态不再回退。</p>
 *
 * @param id               主键，未落库时可为 0
 * @param snapshotId       派生它的快照，可为 null（快照清理后置空）
 * @param instId           合约标识
 * @param side             方向，LONG / SHORT
 * @param rule             产生该信号的入场规则名
 * @param score            出信号时的综合分
 * @param rank             出信号时的名次
 * @param priceAtSignal    出信号时的参考价，事后算滑点用
 * @param signalTsMs       出信号时刻（毫秒）
 * @param ttlMs            有效期（毫秒），超过 signalTsMs + ttlMs 即过期
 * @param status           状态，见本类常量
 * @param rejectReason     被拒绝时的原因，其余为 null
 * @param shadowPositionId 采纳后的影子持仓 id，未采纳为 null
 */
public record EntrySignalRow(
        long id,
        Long snapshotId,
        String instId,
        String side,
        String rule,
        Double score,
        Integer rank,
        Double priceAtSignal,
        long signalTsMs,
        long ttlMs,
        String status,
        String rejectReason,
        Long shadowPositionId) {

    /** 待采纳：唯一可以转移到其它状态的起点。 */
    public static final String PENDING = "PENDING";
    /** 已采纳并开出影子持仓。 */
    public static final String TAKEN = "TAKEN";
    /** 超过 TTL 未被采纳。 */
    public static final String EXPIRED = "EXPIRED";
    /** 被门禁或风控拒绝。 */
    public static final String REJECTED = "REJECTED";

    public static final String SIDE_LONG = "LONG";
    public static final String SIDE_SHORT = "SHORT";
}