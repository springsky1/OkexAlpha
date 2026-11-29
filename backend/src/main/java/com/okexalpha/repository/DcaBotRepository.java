package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.DcaBotRow;

/**
 * 官方合约马丁机器人（{@code okx_dca_bot}）的本地登记表读写。
 *
 * <p>这一层只做「记录事实」，不做任何判定：判定属于 CoinHealthRules / DcaRules。
 * 唯一有点技巧的是 {@link #upsertCreate}：建仓时落一行、之后每次对账只更新 state 与 last_seen_at，
 * 绝不能因为对账把 params_snapshot 覆盖掉——它是建仓原件，覆盖了参数漂移就再也测不出来了。</p>
 */
@Repository
public class DcaBotRepository {

    private static final RowMapper<DcaBotRow> MAPPER = (ResultSet rs, int rowNum) -> new DcaBotRow(
            rs.getString("algo_id"),
            rs.getString("inst_id"),
            rs.getString("algo_ord_type"),
            rs.getString("side"),
            rs.getString("state"),
            rs.getObject("state_since", OffsetDateTime.class),
            rs.getString("params_snapshot"),
            rs.getInt("params_version"),
            rs.getObject("investment_usd", Double.class),
            rs.getObject("notional_usd", Double.class),
            rs.getObject("profile_version_at_create", Integer.class),
            rs.getObject("created_at_ms", Long.class),
            rs.getObject("discovered_at", OffsetDateTime.class),
            rs.getObject("last_seen_at", OffsetDateTime.class),
            rs.getObject("closed_at", OffsetDateTime.class),
            rs.getString("stop_reason"),
            rs.getString("source"));

    private final JdbcTemplate jdbcTemplate;

    public DcaBotRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------ 写

    /**
     * 建仓成功后的首次登记。
     *
     * <p>用 {@code ON CONFLICT DO UPDATE} 而不是纯 INSERT：官方 create 偶发超时但实际已建（
     * 客户端重试会撞主键），这种情况应该视为「同一台机器人的补登」，而不是报错中断整批建仓流程。</p>
     *
     * <p>注意冲突分支<b>不覆盖</b> {@code params_snapshot} / {@code created_at_ms}：
     * 那两个是建仓原件，补登不该改写。</p>
     */
    public void upsertCreate(DcaBotRow row) {
        jdbcTemplate.update("""
                INSERT INTO okx_dca_bot (
                    algo_id, inst_id, algo_ord_type, side, state, state_since, params_snapshot, params_version,
                    investment_usd, notional_usd, profile_version_at_create, created_at_ms, discovered_at,
                    last_seen_at, closed_at, stop_reason, source
                ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, now(), now(), NULL, NULL, ?)
                ON CONFLICT (algo_id) DO UPDATE SET
                    state = EXCLUDED.state,
                    side = COALESCE(okx_dca_bot.side, EXCLUDED.side),
                    last_seen_at = now(),
                    investment_usd = COALESCE(okx_dca_bot.investment_usd, EXCLUDED.investment_usd),
                    notional_usd = COALESCE(okx_dca_bot.notional_usd, EXCLUDED.notional_usd)
                """,
                row.algoId(), row.instId(), row.algoOrdType(), row.side(), row.state(), row.stateSince(),
                row.paramsSnapshot(), row.paramsVersion(), row.investmentUsd(), row.notionalUsd(),
                row.profileVersionAtCreate(), row.createdAtMs(), row.source());
    }

    /**
     * 对账时更新「还在，且当前是什么状态」。
     *
     * <p>{@code state_since} 只在 state 真的变化时重置：如果每轮都刷新，
     * 「停在 stopping 已 45 分钟」这种关键信号会被自己的刷新抹平，DCA_STATE_STUCK 永远不触发。</p>
     *
     * @return 影响行数（0 表示本地没有这台机器人，调用方应转为发现流程）
     */
    public int touch(String algoId, String instId, String state, OffsetDateTime seenAt) {
        return jdbcTemplate.update("""
                UPDATE okx_dca_bot SET
                    state = ?,
                    state_since = CASE WHEN okx_dca_bot.state IS DISTINCT FROM ? THEN ? ELSE okx_dca_bot.state_since END,
                    last_seen_at = ?,
                    closed_at = NULL,
                    stop_reason = NULL
                WHERE algo_id = ? AND inst_id = ?
                """, state, state, seenAt, seenAt, algoId, instId);
    }

    /**
     * 登记一台「交易所里有、本地没有」的机器人（网页手工建、或历史遗留）。
     *
     * <p>参数快照留空对象而不是 null：null 与「空快照」在判定层含义不同，
     * 空快照表示「我们确实不知道它当初的参数」，这才是事实。</p>
     */
    public void upsertDiscovered(String algoId, String instId, String algoOrdType, String side, String state,
            String paramsSnapshot, Long createdAtMs, OffsetDateTime seenAt) {
        jdbcTemplate.update("""
                INSERT INTO okx_dca_bot (
                    algo_id, inst_id, algo_ord_type, side, state, state_since, params_snapshot, params_version,
                    created_at_ms, discovered_at, last_seen_at, source
                ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 1, ?, now(), ?, ?)
                ON CONFLICT (algo_id) DO UPDATE SET
                    state = EXCLUDED.state,
                    last_seen_at = EXCLUDED.last_seen_at,
                    closed_at = NULL,
                    stop_reason = NULL
                """,
                algoId, instId, algoOrdType, side, state, seenAt, paramsSnapshot, createdAtMs, seenAt,
                DcaBotRow.SOURCE_DISCOVERED);
    }

    /** 更新参数快照并递增版本号（参数被改过时调用）。 */
    public int bumpParams(String algoId, String paramsSnapshot) {
        return jdbcTemplate.update("""
                UPDATE okx_dca_bot SET params_snapshot = ?::jsonb, params_version = params_version + 1
                WHERE algo_id = ?
                """, paramsSnapshot, algoId);
    }

    /** 本地判定机器人已结束（对账时在 ongoing 列表里找不到它）。 */
    public int markClosed(String algoId, String stopReason, OffsetDateTime closedAt) {
        return jdbcTemplate.update("""
                UPDATE okx_dca_bot SET closed_at = ?, stop_reason = ?, last_seen_at = ?
                WHERE algo_id = ? AND closed_at IS NULL
                """, closedAt, stopReason, closedAt, algoId);
    }

    // ------------------------------------------------------------------ 读

    /** 全部本地仍认为是活的机器人（closed_at IS NULL）。 */
    public List<DcaBotRow> liveBots() {
        return jdbcTemplate.query("""
                SELECT * FROM okx_dca_bot WHERE closed_at IS NULL ORDER BY discovered_at DESC
                """, MAPPER);
    }

    /** 某合约上仍认为是活的机器人。 */
    public List<DcaBotRow> liveBots(String instId) {
        return jdbcTemplate.query("""
                SELECT * FROM okx_dca_bot WHERE closed_at IS NULL AND inst_id = ? ORDER BY discovered_at DESC
                """, MAPPER, instId);
    }

    /** 按 algoId 取一行（含已关闭的）。 */
    public DcaBotRow find(String algoId) {
        List<DcaBotRow> rows = jdbcTemplate.query("SELECT * FROM okx_dca_bot WHERE algo_id = ?", MAPPER, algoId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 按合约取历史（含已关闭），供「这台币上共跑过几台机器人」类展示。 */
    public List<DcaBotRow> history(String instId, int limit) {
        return jdbcTemplate.query("""
                SELECT * FROM okx_dca_bot WHERE inst_id = ? ORDER BY discovered_at DESC LIMIT ?
                """, MAPPER, instId, Math.max(1, Math.min(500, limit)));
    }

    /** 本地仍认为是活的机器人台数（系统层自检用）。 */
    public long liveCount() {
        Long n = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_dca_bot WHERE closed_at IS NULL", Long.class);
        return n == null ? 0L : n;
    }
}
