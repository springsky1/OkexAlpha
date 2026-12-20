package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.okexalpha.domain.ScreenRealBotRow;

/** okx_screen_real_bot 的读写：CLAIMED 占位提交后调用 OKX，再落 CREATED / FAILED。 */
@Repository
public class ScreenRealBotRepository {

    private static final String COLUMNS = "id, signal_id, snapshot_id, inst_id, side, status, algo_id,"
            + " strategy_id, init_ord_amt, safety_ord_amt, investment_usd, notional_usd, params_json, body_json,"
            + " gate_json, error, created_at_ms, updated_at_ms";

    private static final RowMapper<ScreenRealBotRow> MAPPER = ScreenRealBotRepository::map;

    private final JdbcTemplate jdbc;

    public ScreenRealBotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 独立事务立即提交：占位落库后再调交易所，并发请求能被唯一索引挡住。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public long insertClaim(long signalId, Long snapshotId, String instId, String side, long nowMs) {
        Long id = jdbc.queryForObject("INSERT INTO okx_screen_real_bot (signal_id, snapshot_id, inst_id, side,"
                + " status, created_at_ms, updated_at_ms) VALUES (?, ?, ?, ?, 'CLAIMED', ?, ?) RETURNING id",
                Long.class, signalId, snapshotId, instId, side, nowMs, nowMs);
        if (id == null) {
            throw new IllegalStateException("insert okx_screen_real_bot returned no id");
        }
        return id;
    }

    public int markCreated(long id, String algoId, Long strategyId, double initOrdAmt, double safetyOrdAmt,
            double investmentUsd, double notionalUsd, String paramsJson, String bodyJson, String gateJson,
            long nowMs) {
        return jdbc.update("UPDATE okx_screen_real_bot SET status='CREATED', algo_id=?, strategy_id=?,"
                + " init_ord_amt=?, safety_ord_amt=?, investment_usd=?, notional_usd=?, params_json=?::jsonb,"
                + " body_json=?::jsonb, gate_json=?::jsonb, error=NULL, updated_at_ms=? WHERE id=? AND status='CLAIMED'",
                algoId, strategyId, initOrdAmt, safetyOrdAmt, investmentUsd, notionalUsd, paramsJson, bodyJson,
                gateJson, nowMs, id);
    }

    public int markFailed(long id, String error, String paramsJson, String bodyJson, String gateJson, long nowMs) {
        return jdbc.update("UPDATE okx_screen_real_bot SET status='FAILED', error=?,"
                + " params_json=coalesce(?::jsonb, params_json), body_json=coalesce(?::jsonb, body_json),"
                + " gate_json=coalesce(?::jsonb, gate_json), updated_at_ms=? WHERE id=? AND status='CLAIMED'",
                error, paramsJson, bodyJson, gateJson, nowMs, id);
    }

    /** 某信号是否已有占位中或已创建的真实马丁记录（成功真实开单后禁止再采纳进影子账本）。 */
    public boolean existsActiveForSignal(long signalId) {
        Boolean exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM okx_screen_real_bot"
                + " WHERE signal_id=? AND status IN ('CLAIMED','CREATED'))", Boolean.class, signalId);
        return Boolean.TRUE.equals(exists);
    }

    public Optional<ScreenRealBotRow> findActiveBySignalId(long signalId) {
        List<ScreenRealBotRow> rows = jdbc.query("SELECT " + COLUMNS + " FROM okx_screen_real_bot"
                + " WHERE signal_id=? AND status IN ('CLAIMED','CREATED') ORDER BY id DESC LIMIT 1",
                MAPPER, signalId);
        return rows == null || rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public boolean existsClaimedInst(String instId) {
        Boolean exists = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM okx_screen_real_bot"
                + " WHERE inst_id=? AND status='CLAIMED')", Boolean.class, instId);
        return Boolean.TRUE.equals(exists);
    }

    public long countCreatedSince(long sinceMs) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM okx_screen_real_bot WHERE status='CREATED'"
                + " AND created_at_ms >= ?", Long.class, sinceMs);
        return n == null ? 0L : n;
    }

    public double sumCreatedNotionalSince(long sinceMs) {
        Double sum = jdbc.queryForObject("SELECT coalesce(sum(notional_usd),0) FROM okx_screen_real_bot"
                + " WHERE status='CREATED' AND created_at_ms >= ?", Double.class, sinceMs);
        return sum == null ? 0d : sum;
    }

    /** 该合约是否已有占位中 / 已创建的真实马丁机器人（同一合约不允许并发开两台）。 */
    public Optional<ScreenRealBotRow> findActiveByInst(String instId) {
        List<ScreenRealBotRow> rows = jdbc.query("SELECT " + COLUMNS + " FROM okx_screen_real_bot"
                + " WHERE inst_id=? AND status IN ('CLAIMED','CREATED') ORDER BY id DESC LIMIT 1",
                MAPPER, instId);
        return rows == null || rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 当前仍算「活」的真实马丁机器人数量（CREATED；CLAIMED 另算在途）。 */
    public long countActive() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM okx_screen_real_bot WHERE status='CREATED'", Long.class);
        return n == null ? 0L : n;
    }

    public long countClaimed() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM okx_screen_real_bot WHERE status='CLAIMED'", Long.class);
        return n == null ? 0L : n;
    }

    public List<ScreenRealBotRow> latest(int limit) {
        List<ScreenRealBotRow> rows = jdbc.query("SELECT " + COLUMNS + " FROM okx_screen_real_bot"
                + " ORDER BY created_at_ms DESC, id DESC LIMIT ?", MAPPER, limit);
        return rows == null ? List.of() : rows;
    }

    /** 每条信号最近一次真实开单尝试（含 FAILED）。 */
    public Map<Long, ScreenRealBotRow> latestBySignalIds(List<Long> signalIds) {
        if (signalIds == null || signalIds.isEmpty()) {
            return Map.of();
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < signalIds.size(); i++) {
            if (i > 0) {
                in.append(',');
            }
            in.append('?');
        }
        List<Object> args = new ArrayList<>(signalIds);
        List<ScreenRealBotRow> rows = jdbc.query("SELECT DISTINCT ON (signal_id) " + COLUMNS
                + " FROM okx_screen_real_bot WHERE signal_id IN (" + in + ") ORDER BY signal_id, id DESC",
                MAPPER, args.toArray());
        Map<Long, ScreenRealBotRow> out = new LinkedHashMap<>();
        for (ScreenRealBotRow row : rows) {
            out.put(row.signalId(), row);
        }
        return out;
    }

    private static ScreenRealBotRow map(ResultSet rs, int rowNum) throws SQLException {
        long snapshotId = rs.getLong("snapshot_id");
        Long snapshot = rs.wasNull() ? null : snapshotId;
        long strategyId = rs.getLong("strategy_id");
        Long strategy = rs.wasNull() ? null : strategyId;
        return new ScreenRealBotRow(
                rs.getLong("id"), rs.getLong("signal_id"), snapshot, rs.getString("inst_id"),
                rs.getString("side"), rs.getString("status"), rs.getString("algo_id"), strategy,
                nullableDouble(rs, "init_ord_amt"), nullableDouble(rs, "safety_ord_amt"),
                nullableDouble(rs, "investment_usd"), nullableDouble(rs, "notional_usd"),
                rs.getString("params_json"), rs.getString("body_json"), rs.getString("gate_json"),
                rs.getString("error"), rs.getLong("created_at_ms"), rs.getLong("updated_at_ms"));
    }

    private static Double nullableDouble(ResultSet rs, String col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }
}
