package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.ObjectMapper;

/**
 * 处置动作流水（G4 冷却的依据）。
 *
 * <p>与 {@code okx_health_verdict} 的分工：verdict 记「判了什么」，本表记「真的动了什么手」。
 * 分开是因为两者不必一一对应——同一轮可以只有结论没有动作（auto-exit 关闭时永远如此），
 * 而冷却只关心「手」什么时候动过。</p>
 *
 * <p>写失败绝不能让体检崩掉：调用方所有写入都吞异常只记日志，本类只负责把 SQL 写对。</p>
 */
@Repository
public class HealthActionLogRepository {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public HealthActionLogRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /** 记一条动作。{@code metric} 允许为空（序列化失败也退化成空对象，不抛）。 */
    public int insert(String objectKind, String objectId, String rule, String action, String reason,
            Map<String, Object> metric, String operator) {
        return jdbcTemplate.update("""
                INSERT INTO okx_health_action_log (object_kind, object_id, rule, action, reason, metric, operator)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                """, objectKind, objectId, rule, action, reason, json(metric), operator);
    }

    /** 某对象某规则最近一次动作的时刻；从未动作返回 empty。 */
    public Optional<OffsetDateTime> lastActedAt(String objectKind, String objectId, String rule) {
        List<OffsetDateTime> rows = jdbcTemplate.queryForList("""
                SELECT max(acted_at) FROM okx_health_action_log
                WHERE object_kind = ? AND object_id = ? AND rule = ?
                """, OffsetDateTime.class, objectKind, objectId, rule);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(rows.get(0));
    }

    /** 某对象最近一次动作的时刻（不分规则）；从未动作返回 empty。 */
    public Optional<OffsetDateTime> lastActedAt(String objectKind, String objectId) {
        List<OffsetDateTime> rows = jdbcTemplate.queryForList("""
                SELECT max(acted_at) FROM okx_health_action_log
                WHERE object_kind = ? AND object_id = ?
                """, OffsetDateTime.class, objectKind, objectId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(rows.get(0));
    }

    /** 最近的若干条动作，倒序。 */
    public List<Map<String, Object>> recent(int limit) {
        int cap = Math.min(Math.max(limit, 1), 500);
        return jdbcTemplate.query("""
                SELECT acted_at, object_kind, object_id, rule, action, reason, operator
                FROM okx_health_action_log ORDER BY acted_at DESC LIMIT ?
                """, (rs, i) -> row(rs), cap);
    }

    /** 计数：确认动作表没有因为重复写入而膨胀。 */
    public long count() {
        Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_health_action_log", Long.class);
        return n == null ? 0L : n;
    }

    private Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("actedAt", rs.getObject("acted_at", OffsetDateTime.class));
        out.put("objectKind", rs.getString("object_kind"));
        out.put("objectId", rs.getString("object_id"));
        out.put("rule", rs.getString("rule"));
        out.put("action", rs.getString("action"));
        out.put("reason", rs.getString("reason"));
        out.put("operator", rs.getString("operator"));
        return out;
    }

    private String json(Map<String, Object> metric) {
        if (metric == null || metric.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(metric);
        } catch (RuntimeException ex) {
            return "{}";
        }
    }
}