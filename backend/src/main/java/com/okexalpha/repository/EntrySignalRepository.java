package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.EntrySignalRow;

/**
 * 入场信号的读写与状态机。
 *
 * <p>状态转移一律用「带前置状态的条件更新」表达，返回值就是抢到的行数：
 * 两个请求同时采纳同一条信号时，只有一个拿到 1，另一个拿到 0，
 * 上层据此判断要不要重复开单，而不是先查再改（那中间有竞态窗口）。</p>
 */
@Repository
public class EntrySignalRepository {

    private static final String COLUMNS = "id, snapshot_id, inst_id, side, rule, score, rank, price_at_signal,"
            + " signal_ts_ms, ttl_ms, status, reject_reason, shadow_position_id";

    private static final String INSERT_SIGNAL = "INSERT INTO okx_entry_signal (snapshot_id, inst_id, side, rule,"
            + " score, rank, price_at_signal, signal_ts_ms, ttl_ms, status, reject_reason, shadow_position_id)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id";

    private static final String MARK_TAKEN = "UPDATE okx_entry_signal SET status = 'TAKEN', shadow_position_id = ?"
            + " WHERE id = ? AND status = 'PENDING'";

    private static final String EXPIRE = "UPDATE okx_entry_signal SET status = 'EXPIRED'"
            + " WHERE status = 'PENDING' AND signal_ts_ms + ttl_ms <= ?";

    /** 真实马丁开单成功：信号置 TAKEN，但不写影子持仓 id（真实单与影子账本互不冒充）。 */
    private static final String MARK_TAKEN_REAL = "UPDATE okx_entry_signal SET status = 'TAKEN'"
            + " WHERE id = ? AND status = 'PENDING'";

    private static final RowMapper<EntrySignalRow> MAPPER = EntrySignalRepository::map;

    private final JdbcTemplate jdbc;

    public EntrySignalRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 写一条信号，返回自增主键。 */
    public long insert(EntrySignalRow row) {
        Long id = jdbc.queryForObject(INSERT_SIGNAL, Long.class, new Object[] {
                row.snapshotId(),
                row.instId(),
                row.side(),
                row.rule(),
                row.score(),
                row.rank(),
                row.priceAtSignal(),
                row.signalTsMs(),
                row.ttlMs(),
                row.status() == null ? EntrySignalRow.PENDING : row.status(),
                row.rejectReason(),
                row.shadowPositionId() });
        return id == null ? 0L : id;
    }

    /**
     * 把 PENDING 信号标记为已采纳。
     *
     * @return 1 表示抢到了；0 表示信号不存在、已过期或已被别人采纳
     */
    public int markTaken(long id, long shadowPositionId) {
        return jdbc.update(MARK_TAKEN, new Object[] { shadowPositionId, id });
    }

    /** 真实马丁开单成功后把 PENDING 信号标成 TAKEN；0 表示并发里被别人先改了。 */
    public int markTakenReal(long id) {
        return jdbc.update(MARK_TAKEN_REAL, new Object[] { id });
    }

    /** 指定快照的待采纳信号，按 rank 升序（批量预览/开单用）。 */
    public List<EntrySignalRow> findPendingBySnapshot(long snapshotId, int limit) {
        List<EntrySignalRow> rows = jdbc.query("SELECT " + COLUMNS + " FROM okx_entry_signal"
                + " WHERE snapshot_id = ? AND status = 'PENDING' ORDER BY rank NULLS LAST, id LIMIT ?",
                MAPPER, new Object[] { snapshotId, limit });
        return rows == null ? List.of() : rows;
    }

    /** 把已超过 TTL 仍待采纳的信号置为过期，返回变更行数。 */
    public int expireOverdue(long nowMs) {
        return jdbc.update(EXPIRE, new Object[] { nowMs });
    }

    /** 按状态取最近信号（倒序），status 为空时取全部。 */
    public List<EntrySignalRow> recent(String status, int limit) {
        boolean filter = status != null && !status.isBlank();
        String sql = "SELECT " + COLUMNS + " FROM okx_entry_signal"
                + (filter ? " WHERE status = ?" : "")
                + " ORDER BY signal_ts_ms DESC LIMIT ?";
        List<Object> args = filter ? List.of(status, limit) : List.of(limit);
        List<EntrySignalRow> rows = jdbc.query(sql, MAPPER, args.toArray());
        return rows == null ? List.of() : rows;
    }

    /** 按 id 点查一条信号；采纳前要先拿到 instId / side / 报价，列表翻页取不到这一条。 */
    public java.util.Optional<EntrySignalRow> findById(long id) {
        String sql = "SELECT " + COLUMNS + " FROM okx_entry_signal WHERE id = ?";
        List<EntrySignalRow> rows = jdbc.query(sql, MAPPER, new Object[] {id});
        return rows == null || rows.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(rows.get(0));
    }

    private static EntrySignalRow map(ResultSet rs, int rowNum) throws SQLException {
        long snapshotId = rs.getLong("snapshot_id");
        Long snapshotOrNull = rs.wasNull() ? null : snapshotId;
        double score = rs.getDouble("score");
        Double scoreOrNull = rs.wasNull() ? null : score;
        int rank = rs.getInt("rank");
        Integer rankOrNull = rs.wasNull() ? null : rank;
        double price = rs.getDouble("price_at_signal");
        Double priceOrNull = rs.wasNull() ? null : price;
        long positionId = rs.getLong("shadow_position_id");
        Long positionOrNull = rs.wasNull() ? null : positionId;
        return new EntrySignalRow(
                rs.getLong("id"),
                snapshotOrNull,
                rs.getString("inst_id"),
                rs.getString("side"),
                rs.getString("rule"),
                scoreOrNull,
                rankOrNull,
                priceOrNull,
                rs.getLong("signal_ts_ms"),
                rs.getLong("ttl_ms"),
                rs.getString("status"),
                rs.getString("reject_reason"),
                positionOrNull);
    }
}