package com.okexalpha.repository;

import java.sql.ResultSet;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.RunningEquityRecord;

/**
 * okx_running_equity 的读写：只追加 + 按 (item_kind, item_key) 取一段曲线 + 按保留期清理。
 *
 * <p>这个仓库有意只做三件事，不含任何盈亏推导：曲线是观测累积，算法全在 RunningOrderService 里，
 * 这样「算法变了」不会让历史曲线跟着变成另一种含义。</p>
 */
@Repository
public class RunningEquityRepository {

    /** 采样点的读回列（detail 不参与曲线，不取，省 IO）。 */
    private static final String SERIES_COLUMNS =
            "item_kind, item_key, ts_ms, equity_usd, invested_usd, realized_pnl_usd, "
                    + "unrealized_pnl_usd, total_pnl_usd, return_pct";

    private static final RowMapper<RunningEquityRecord> MAPPER = (ResultSet rs, int rowNum) -> new RunningEquityRecord(
            rs.getString("item_kind"),
            rs.getString("item_key"),
            rs.getLong("ts_ms"),
            rs.getObject("equity_usd", Double.class),
            rs.getObject("invested_usd", Double.class),
            rs.getObject("realized_pnl_usd", Double.class),
            rs.getObject("unrealized_pnl_usd", Double.class),
            rs.getObject("total_pnl_usd", Double.class),
            rs.getObject("return_pct", Double.class));

    /** 冲突键 (item_kind, item_key, ts_ms) 撞了就 DO NOTHING：采样只追加，绝不回改上一轮的观测。 */
    private static final String INSERT_SQL = """
            INSERT INTO okx_running_equity (
                item_kind, item_key, ts_ms, equity_usd, invested_usd, realized_pnl_usd,
                unrealized_pnl_usd, total_pnl_usd, return_pct
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (item_kind, item_key, ts_ms) DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;

    public RunningEquityRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 写一个采样点；返回 1 表示新落一行，0 表示同键同毫秒已存在被跳过。 */
    public int insert(RunningEquityRecord point) {
        return jdbcTemplate.update(INSERT_SQL,
                point.itemKind(), point.itemKey(), point.tsMs(), point.equityUsd(), point.investedUsd(),
                point.realizedPnlUsd(), point.unrealizedPnlUsd(), point.totalPnlUsd(), point.returnPct());
    }

    /** 一轮采样的批量写入（同轮同毫秒仍然各自 DO NOTHING）。 */
    public int[] insertAll(List<RunningEquityRecord> points) {
        if (points == null || points.isEmpty()) {
            return new int[0];
        }
        return jdbcTemplate.batchUpdate(INSERT_SQL, points.stream()
                .map(point -> new Object[] {
                        point.itemKind(), point.itemKey(), point.tsMs(), point.equityUsd(), point.investedUsd(),
                        point.realizedPnlUsd(), point.unrealizedPnlUsd(), point.totalPnlUsd(), point.returnPct() })
                .toList());
    }

    /**
     * 取某运行项最近 {@code limit} 个点，返回<b>按 ts_ms 升序</b>。
     *
     * <p>先倒序取最近 N 条再整体反转：曲线只关心最近的窗口，从最老一条开始升序扫全表会随保留天数线性变慢。</p>
     */
    public List<RunningEquityRecord> series(String itemKind, String itemKey, int limit) {
        return jdbcTemplate.query("""
                SELECT %s FROM (
                    SELECT %s FROM okx_running_equity
                    WHERE item_kind = ? AND item_key = ?
                    ORDER BY ts_ms DESC
                    LIMIT ?
                ) recent
                ORDER BY ts_ms ASC
                """.formatted(SERIES_COLUMNS, SERIES_COLUMNS), MAPPER, itemKind, itemKey, limit);
    }

    /** 删掉 ts_ms 早于 cutOffMs 的采样点（保留期清理）；返回删除行数。 */
    public int deleteOlderThan(long cutOffMs) {
        return jdbcTemplate.update("DELETE FROM okx_running_equity WHERE ts_ms < ?", cutOffMs);
    }

    /** 某运行项当前累计的采样点数（诊断/测试用）。 */
    public long count(String itemKind, String itemKey) {
        Long n = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_running_equity WHERE item_kind = ? AND item_key = ?",
                Long.class, itemKind, itemKey);
        return n == null ? 0L : n;
    }
}