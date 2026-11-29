package com.okexalpha.domain;

import java.time.OffsetDateTime;

/**
 * 一个官方合约马丁机器人（DCA bot）的本地登记行（okx_dca_bot 一行）。
 *
 * <p>这张表存在的唯一理由：官方 create 响应里的 {@code algoId} 此前从不落库，
 * 导致健康度无法回答三个最基本的问题——「这个在跑的机器人是按什么参数建的」
 * 「它跟交易所现在那台还是同一台吗」「它是不是已经没了」。没有本地主键，
 * 参数漂移、机器人消失、孤儿机器人这三类规则全部无从判断。</p>
 *
 * <p>注意 {@code paramsSnapshot} 是<b>建仓时刻</b>提交给官方的那份参数，不是当前参数：
 * 它的用途是与交易所实际参数做比对，所以它必须保持「历史原件」语义，
 * 一旦跟着改就失去了比对价值。参数变化时递增 {@code paramsVersion} 并存新快照。</p>
 *
 * @param algoId          官方机器人 ID（主键，ongoing/history/positions/sub-orders 全以它为键）
 * @param instId          合约 ID
 * @param algoOrdType     机器人类型，固定 contract_dca
 * @param side            方向 long / short（取自官方 direction）
 * @param state           官方 state 镜像（running / stopping / pending_signal / no_close_position / starting）
 * @param stateSince      当前 state 的起始时刻（由本地首次观测到该 state 的时间推断，官方不给）
 * @param paramsSnapshot  建仓参数快照（JSON 文本）
 * @param paramsVersion   快照版本号，每次快照变化递增
 * @param investmentUsd   机器人总投入保证金（首单 + 各层加仓）
 * @param notionalUsd     全成交态名义额
 * @param profileVersionAtCreate 建仓时该币的画像版本，供复盘「当时的小币判定是否合理」
 * @param createdAtMs     官方 createTime（epoch ms），缺失时为首次发现时间
 * @param discoveredAt    本地首次登记时刻
 * @param lastSeenAt      最后一次在官方列表里看到它的时刻
 * @param closedAt        本地判定它已结束的时刻；null 表示仍认为是活的
 * @param stopReason      结束原因（官方 state 或本地对账结论）
 * @param source          CREATE = 本系统下单后落库；DISCOVERED = 对账时发现（网页手工建、历史遗留）
 */
public record DcaBotRow(
        String algoId,
        String instId,
        String algoOrdType,
        String side,
        String state,
        OffsetDateTime stateSince,
        String paramsSnapshot,
        int paramsVersion,
        Double investmentUsd,
        Double notionalUsd,
        Integer profileVersionAtCreate,
        Long createdAtMs,
        OffsetDateTime discoveredAt,
        OffsetDateTime lastSeenAt,
        OffsetDateTime closedAt,
        String stopReason,
        String source) {

    /** 本系统下单后落库。 */
    public static final String SOURCE_CREATE = "CREATE";

    /** 对账时从交易所发现（网页手工建、历史遗留）。 */
    public static final String SOURCE_DISCOVERED = "DISCOVERED";

    /** 官方 state：正常运转。 */
    public static final String STATE_RUNNING = "running";

    /** 官方 state：正在停止（撤单中）。 */
    public static final String STATE_STOPPING = "stopping";

    /** 官方 state：等待信号。 */
    public static final String STATE_PENDING_SIGNAL = "pending_signal";

    /** 官方 state：无持仓（首单未成交或已止盈清仓）。 */
    public static final String STATE_NO_CLOSE_POSITION = "no_close_position";

    /** 官方 state：启动中。 */
    public static final String STATE_STARTING = "starting";

    /** 仍在运行的 state 集合：只有这些才需要做持仓侧的体检。 */
    public static final java.util.Set<String> LIVE_STATES = java.util.Set.of(STATE_RUNNING, STATE_STARTING);

    /** 本地仍认为是活的（没被对账关掉）。 */
    public boolean live() {
        return closedAt == null;
    }

    /** 这个 state 是否需要做「有仓位」类体检（no_close_position 阶段没有仓位，不该报强平风险）。 */
    public boolean holdsPosition() {
        return state == null || LIVE_STATES.contains(state) || STATE_PENDING_SIGNAL.equals(state);
    }
}