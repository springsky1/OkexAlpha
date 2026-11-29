package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.HealthStateRow;

/**
 * okx_health_state：每个 (对象, 规则) 的跨轮状态。
 *
 * <p>这一层只负责「把状态读出来、把新状态写回去」，所有关于「几轮才升级」的决策在
 * {@link com.okexalpha.strategy.health.HealthArbiter} 里，保持可测。</p>
 *
 * <p>写入口只有 {@link #upsert}：状态机的每一步都是「读旧值 → 算新值 → 整行覆盖」，
 * 分散成多个 update 语句很容易出现「计数更新了但级别没更新」的半状态。</p>
 */
@Repository
public class HealthStateRepository {

    private static final RowMapper<HealthStateRow> MAPPER = (ResultSet rs, int rowNum) -> new HealthStateRow(
            rs.getString("object_kind"),
            rs.getString("object_id"),
            rs.getString("rule"),
            rs.getString("level"),
            rs.getString("prev_level"),
            rs.getInt("confirmation_count"),
            rs.getInt("release_count"),
            rs.getObject("last_seen_at", OffsetDateTime.class),
            rs.getObject("pinned_until", OffsetDateTime.class),
            rs.getString("pinned_by"),
            rs.getString("suppressed_level"),
            rs.getString("metric"),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final String COLUMNS = """
            object_kind, object_id, rule, level, prev_level, confirmation_count, release_count,
            last_seen_at, pinned_until, pinned_by, suppressed_level, metric::text AS metric, updated_at
            """;

    private final JdbcTemplate jdbcTemplate;

    public HealthStateRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 读一条状态；没有则空（首次出现的对象）。 */
    public Optional<HealthStateRow> find(String objectKind, String objectId, String rule) {
        List<HealthStateRow> rows = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_state "
                        + "WHERE object_kind = ? AND object_id = ? AND rule = ?",
                MAPPER, objectKind, objectId, rule);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 一次性读出某类对象的全部状态，避免逐条规则查库。 */
    public List<HealthStateRow> findByKind(String objectKind) {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM okx_health_state WHERE object_kind = ?",
                MAPPER, objectKind);
    }

    /** 当前所有生效级别达到或超过 {@code level} 的行（门禁只查这个）。 */
    public List<HealthStateRow> atLeast(String level, int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_state "
                        + "WHERE level = ? ORDER BY updated_at DESC LIMIT ?",
                MAPPER, level, limit);
    }

    /** 该对象在当前所有规则上的状态（按币/按机器人详情页用）。 */
    public List<HealthStateRow> forObject(String objectKind, String objectId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_state "
                        + "WHERE object_kind = ? AND object_id = ? ORDER BY rule",
                MAPPER, objectKind, objectId);
    }

    /**
     * 整行覆盖写。
     *
     * <p>{@code prev_level} 由调用方给（它是「上一轮生效级别」，不能用 ON CONFLICT 的 EXCLUDED.level 推断，
     * 因为一次更新里 level 可能因为确认计数没到而保持不变，此时 prev 必须仍是更早的那一级）。</p>
     */
    public void upsert(HealthStateRow row) {
        jdbcTemplate.update("""
                INSERT INTO okx_health_state (object_kind, object_id, rule, level, prev_level,
                        confirmation_count, release_count, last_seen_at, pinned_until, pinned_by,
                        suppressed_level, metric, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, now())
                ON CONFLICT (object_kind, object_id, rule) DO UPDATE SET
                    prev_level = EXCLUDED.prev_level,
                    level = EXCLUDED.level,
                    confirmation_count = EXCLUDED.confirmation_count,
                    release_count = EXCLUDED.release_count,
                    last_seen_at = EXCLUDED.last_seen_at,
                    pinned_until = EXCLUDED.pinned_until,
                    pinned_by = EXCLUDED.pinned_by,
                    suppressed_level = EXCLUDED.suppressed_level,
                    metric = EXCLUDED.metric,
                    updated_at = now()
                """,
                row.objectKind(), row.objectId(), row.rule(), row.level(), row.prevLevel(),
                row.confirmationCount(), row.releaseCount(), row.lastSeenAt(), row.pinnedUntil(), row.pinnedBy(),
                row.suppressedLevel(), row.metricJson());
    }

    /** 人工 pin：到期时间与操作者。传 null 到期时间即取消 pin。 */
    public int pin(String objectKind, String objectId, String rule, OffsetDateTime until, String by) {
        return jdbcTemplate.update("""
                UPDATE okx_health_state SET pinned_until = ?, pinned_by = ?, updated_at = now()
                WHERE object_kind = ? AND object_id = ? AND rule = ?
                """, until, by, objectKind, objectId, rule);
    }

    /** 删除某个对象的全部状态（对象消失时清理，避免历史状态被新对象复用）。 */
    public int deleteObject(String objectKind, String objectId) {
        return jdbcTemplate.update("DELETE FROM okx_health_state WHERE object_kind = ? AND object_id = ?",
                objectKind, objectId);
    }

    /** 计数：便于自检端点确认状态表没有无限膨胀。 */
    public long count() {
        Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_health_state", Long.class);
        return n == null ? 0L : n;
    }

    @SuppressWarnings("unused")
    private static String text(ResultSet rs, String column) throws SQLException {
        return rs.getString(column);
    }
}

