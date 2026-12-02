package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;

/**
 * 筛选快照与明细的读写。
 *
 * <p>只做「存下来 / 读出来」，不含任何打分或过滤判断——那些在 service 层，
 * 否则一次规则调整就要改仓库，而仓库是最难单测的一层。</p>
 */
@Repository
public class ScreenSnapshotRepository {

    private static final String SNAPSHOT_COLUMNS = "id, run_id, created_at_ms, universe_size, passed_count,"
            + " rejected_count, weights::text AS weights, params::text AS params";

    private static final String ROW_COLUMNS = "id, snapshot_id, inst_id, score, rank, passed, reject_code,"
            + " components::text AS components";

    private static final String INSERT_SNAPSHOT = "INSERT INTO okx_screen_snapshot (run_id, created_at_ms,"
            + " universe_size, passed_count, rejected_count, weights, params)"
            + " VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb) RETURNING id";

    private static final String INSERT_ROWS = "INSERT INTO okx_screen_row (snapshot_id, inst_id, score, rank,"
            + " passed, reject_code, components)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)"
            + " ON CONFLICT (snapshot_id, inst_id) DO NOTHING";

    private static final String LATEST_SQL = "SELECT " + SNAPSHOT_COLUMNS + " FROM okx_screen_snapshot"
            + " ORDER BY created_at_ms DESC LIMIT 1";

    private static final RowMapper<ScreenSnapshotRow> SNAPSHOT_MAPPER = ScreenSnapshotRepository::mapSnapshot;

    private static final RowMapper<ScreenRow> ROW_MAPPER = ScreenSnapshotRepository::mapRow;

    private final JdbcTemplate jdbc;

    public ScreenSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 写一条快照，返回自增主键。 */
    public long insert(ScreenSnapshotRow row) {
        Long id = jdbc.queryForObject(INSERT_SNAPSHOT, Long.class, new Object[] {
                row.runId(),
                row.createdAtMs(),
                row.universeSize(),
                row.passedCount(),
                row.rejectedCount(),
                json(row.weightsJson()),
                json(row.paramsJson()) });
        return id == null ? 0L : id;
    }

    /**
     * 批量写一轮的明细。空列表直接返回，不发 SQL。
     *
     * <p>冲突时不更新而是忽略：同一份快照的同一条明细重写等价于没写，
     * 这保证了「补偿写」不会把已经落库的原因码改掉。</p>
     */
    public int[] insertRows(long snapshotId, List<ScreenRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return new int[0];
        }
        List<Object[]> args = rows.stream()
                .map(row -> new Object[] {
                        snapshotId,
                        row.instId(),
                        row.score(),
                        row.rank(),
                        row.passed(),
                        row.rejectCode(),
                        json(row.componentsJson()) })
                .toList();
        return jdbc.batchUpdate(INSERT_ROWS, args);
    }

    /** 最近一轮快照（按判定时刻，不按写入时刻）。 */
    public Optional<ScreenSnapshotRow> latest() {
        List<ScreenSnapshotRow> rows = jdbc.query(LATEST_SQL, SNAPSHOT_MAPPER);
        return rows == null || rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 某轮快照的明细。
     *
     * @param passedOnly true 只看通过者；false 连落选者一起看（排查用）
     * @param limit      上限
     */
    public List<ScreenRow> rows(long snapshotId, boolean passedOnly, int limit) {
        String sql = "SELECT " + ROW_COLUMNS + " FROM okx_screen_row WHERE snapshot_id = ?"
                + (passedOnly ? " AND passed = true" : "")
                + " ORDER BY rank ASC NULLS LAST, score DESC NULLS LAST LIMIT ?";
        List<ScreenRow> rows = jdbc.query(sql, ROW_MAPPER, new Object[] { snapshotId, limit });
        return rows == null ? List.of() : rows;
    }

    private static ScreenSnapshotRow mapSnapshot(ResultSet rs, int rowNum) throws SQLException {
        return new ScreenSnapshotRow(
                rs.getLong("id"),
                rs.getString("run_id"),
                rs.getLong("created_at_ms"),
                rs.getInt("universe_size"),
                rs.getInt("passed_count"),
                rs.getInt("rejected_count"),
                rs.getString("weights"),
                rs.getString("params"));
    }

    private static ScreenRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        double score = rs.getDouble("score");
        Double scoreOrNull = rs.wasNull() ? null : score;
        int rank = rs.getInt("rank");
        Integer rankOrNull = rs.wasNull() ? null : rank;
        return new ScreenRow(
                rs.getLong("id"),
                rs.getLong("snapshot_id"),
                rs.getString("inst_id"),
                scoreOrNull,
                rankOrNull,
                rs.getBoolean("passed"),
                rs.getString("reject_code"),
                rs.getString("components"));
    }

    /** jsonb 列不接受 Java null，统一落成空对象。 */
    private static String json(String value) {
        return value == null || value.isBlank() ? "{}" : value;
    }
}