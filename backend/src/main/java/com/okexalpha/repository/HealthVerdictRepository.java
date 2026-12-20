package com.okexalpha.repository;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.HealthVerdictRow;

/**
 * okx_health_verdict：判定流水与事后回填。
 *
 * <p>写入是纯追加，不做更新；唯一的更新路径是 {@link #backfillOutcome}，
 * 它只填 outcome_1h / 4h / 24h 三列与回填时刻，绝不改动判定本身——
 * 如果允许改判定，事后复盘就会变成「用今天认知篡改昨天的账」。</p>
 */
@Repository
public class HealthVerdictRepository {

    private static final RowMapper<HealthVerdictRow> MAPPER = (ResultSet rs, int rowNum) -> new HealthVerdictRow(
            rs.getLong("id"),
            rs.getObject("checked_at", OffsetDateTime.class),
            rs.getString("object_kind"),
            rs.getString("object_id"),
            rs.getString("rule"),
            rs.getString("level"),
            rs.getBoolean("blocking"),
            rs.getObject("k_value", Double.class),
            rs.getObject("p_value", Double.class),
            rs.getObject("profile_version", Integer.class),
            rs.getObject("bot_params_version", Integer.class),
            rs.getString("data_quality"),
            rs.getString("message"),
            rs.getString("metric"),
            rs.getString("action_taken"),
            rs.getString("outcome_1h"),
            rs.getString("outcome_4h"),
            rs.getString("outcome_24h"),
            rs.getObject("outcome_checked_at", OffsetDateTime.class));

    private static final String COLUMNS = """
            id, checked_at, object_kind, object_id, rule, level, blocking, k_value, p_value,
            profile_version, bot_params_version, data_quality, message, metric::text AS metric,
            action_taken, outcome_1h, outcome_4h, outcome_24h, outcome_checked_at
            """;

    private final JdbcTemplate jdbcTemplate;

    public HealthVerdictRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 追加一条判定。返回自增 id。 */
    public long insert(OffsetDateTime checkedAt, String objectKind, String objectId, String rule, String level,
            boolean blocking, Double kValue, Double pValue, Integer profileVersion, Integer botParamsVersion,
            String dataQuality, String message, String metricJson) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO okx_health_verdict (checked_at, object_kind, object_id, rule, level, blocking,
                        k_value, p_value, profile_version, bot_params_version, data_quality, message, metric)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                RETURNING id
                """,
                Long.class,
                checkedAt, objectKind, objectId, rule, level, blocking, kValue, pValue, profileVersion,
                botParamsVersion, dataQuality, message, metricJson);
        return id == null ? 0L : id;
    }

    /** 记录实际执行的动作（NOTIFY / BLOCK_NEW / REDUCE_HALF / CLOSE_ALL）；未执行则保持 null。 */
    public int recordAction(long id, String action) {
        return jdbcTemplate.update("UPDATE okx_health_verdict SET action_taken = ? WHERE id = ?", action, id);
    }

    /** 读取待回填的行：已过 24h 观察窗但仍未回填的最近若干条。 */
    public List<HealthVerdictRow> pendingOutcome(int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_verdict "
                        + "WHERE outcome_24h IS NULL AND checked_at < now() - interval '24 hours' "
                        + "ORDER BY checked_at LIMIT ?",
                MAPPER, limit);
    }

    /** 回填某一档结果（1h / 4h / 24h）。{@code horizon} 只接受这三个值，避免拼出奇怪的列名。 */
    public int backfillOutcome(long id, String horizon, String outcome) {
        String column;
        if ("1h".equals(horizon)) {
            column = "outcome_1h";
        } else if ("4h".equals(horizon)) {
            column = "outcome_4h";
        } else if ("24h".equals(horizon)) {
            column = "outcome_24h";
        } else {
            throw new IllegalArgumentException("unknown horizon: " + horizon);
        }
        return jdbcTemplate.update("UPDATE okx_health_verdict SET " + column + " = ?, "
                + "outcome_checked_at = now() WHERE id = ?", outcome, id);
    }

    /** 按对象查最近若干条判定（详情页用）。 */
    public List<HealthVerdictRow> recent(String objectKind, String objectId, int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_verdict "
                        + "WHERE object_kind = ? AND object_id = ? ORDER BY checked_at DESC LIMIT ?",
                MAPPER, objectKind, objectId, limit);
    }

    /** 同类对象一次往返，各自取最近 limit 条。LATERAL 可按对象索引逐个截断，无需扫描整层流水。 */
    public List<HealthVerdictRow> recentForObjects(String kind, Set<String> ids, int limit) {
        return jdbcTemplate.query("""
                SELECT v.* FROM unnest(?::text[]) AS wanted(id)
                CROSS JOIN LATERAL (
                    SELECT %s FROM okx_health_verdict
                    WHERE object_kind = ? AND object_id = wanted.id
                    ORDER BY checked_at DESC, id DESC LIMIT ?
                ) AS v
                ORDER BY v.object_id, v.checked_at DESC, v.id DESC
                """.formatted(COLUMNS), MAPPER, ids.toArray(String[]::new), kind, limit);
    }

    /** 按规则查最近若干条（校准阈值时按规则看误报率）。 */
    public List<HealthVerdictRow> recentByRule(String rule, int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_verdict WHERE rule = ? ORDER BY checked_at DESC LIMIT ?",
                MAPPER, rule, limit);
    }

    /**
     * 全表最近若干条（判定流水页的默认视图）。
     *
     * <p>与 pendingOutcome 的区别是语义完全不同：那个返回「已过观察窗但还没回填」的队列，给回填任务消费；
     * 这里返回「最近发生了什么」，供人看。两者混用会让页面在数据正常时显示空白——只有回填积压时才有内容，
     * 正是最不该看流水的时候。</p>
     */
    public List<HealthVerdictRow> recentAll(int limit) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM okx_health_verdict ORDER BY checked_at DESC, id DESC LIMIT ?",
                MAPPER, limit);
    }

    /** total 延续旧口径：所有非空 24h 结果，包括 UNKNOWN、N/A。 */
    public record AccuracyCounts(long hits, long total, long misses, long unknownCount,
            long notApplicableCount, long pendingCount) {
        public static final AccuracyCounts EMPTY = new AccuracyCounts(0, 0, 0, 0, 0, 0);
    }

    /** 按判定时间取窗口，一次扫描统计全部规则；NULL 表示尚未回填 24h 结果。 */
    public Map<String, AccuracyCounts> accuracyByRule(int days) {
        Map<String, AccuracyCounts> counts = new HashMap<>();
        jdbcTemplate.query("""
                SELECT rule,
                       count(*) FILTER (WHERE outcome_24h = 'HIT') AS hits,
                       count(*) FILTER (WHERE outcome_24h IS NOT NULL) AS total,
                       count(*) FILTER (WHERE outcome_24h = 'MISS') AS misses,
                       count(*) FILTER (WHERE outcome_24h = 'UNKNOWN') AS unknown_count,
                       count(*) FILTER (WHERE outcome_24h = 'N/A') AS not_applicable_count,
                       count(*) FILTER (WHERE outcome_24h IS NULL) AS pending_count
                FROM okx_health_verdict
                WHERE checked_at > now() - ? * interval '1 day'
                GROUP BY rule
                """, rs -> {
                    counts.put(rs.getString("rule"), new AccuracyCounts(rs.getLong("hits"), rs.getLong("total"),
                            rs.getLong("misses"), rs.getLong("unknown_count"), rs.getLong("not_applicable_count"),
                            rs.getLong("pending_count")));
                }, days);
        return counts;
    }

    /**
     * 分批清理判定流水，只保留最近 {@code keepDays} 天。
     *
     * <p>这张表是「判定账本」：每条判定都要等 1h/4h/24h 观察窗回填结果，回填之后它的价值
     * 就只剩校准准确率。2026-12-02 实测 120 万行 / 477 MB 仍在涨，而 page 只查最近若干条。</p>
     *
     * <p>保护逻辑：只删已经回填过 outcome_24h 的行。没回填的是「待观察队列」，删了回填任务就
     * 永远等不到它，准确率统计会凭空少一批样本。</p>
     *
     * @return 本批实际删除的行数（&lt; limit 表示已经删到头）
     */
    public int purgeOlderThan(int keepDays, int limit) {
        int days = Math.max(1, keepDays);
        int batch = Math.max(1, limit);
        return jdbcTemplate.update("""
                DELETE FROM okx_health_verdict
                 WHERE id IN (SELECT id FROM okx_health_verdict
                               WHERE checked_at < now() - (? || ' days')::interval
                                 AND outcome_24h IS NOT NULL
                               ORDER BY checked_at LIMIT ?)
                """, days, batch);
    }

    public long count() {
        Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_health_verdict", Long.class);
        return n == null ? 0L : n;
    }
}
