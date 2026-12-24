package com.okexalpha.repository;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.AutopilotRunRow;
import com.okexalpha.strategy.engine.ParamRanges;

import tools.jackson.databind.ObjectMapper;

/**
 * 自动寻优（autopilot）持久化：单行配置 + 执行记录。
 *
 * <p>配置只有一行（{@code id=1}），读不到时返回内存默认值（关闭），不抛异常——
 * 页面在迁移尚未执行时也要能打开。</p>
 */
@Repository
public class AutopilotRepository {

    /** 自动寻优默认使用的参数范围预设 key（= 后端内置的 2880 组低杠杆浅层网格）。 */
    public static final String DEFAULT_PRESET = "default";

    /** 单行配置（okx_autopilot_config）。 */
    public record Config(boolean enabled, int intervalDays, String runAt, String bar, int coinLimit, int combos,
            boolean autoPromote, boolean autoShadow, boolean autoReal, int maxRealOrders, String preset,
            String updatedBy, OffsetDateTime updatedAt, ParamRanges paramRanges) {

        public static Config defaults() {
            return new Config(false, 1, "09:30", "1m", 12, 400, true, true, false, 3, DEFAULT_PRESET, null, null, null);
        }
    }

    private static final String RUN_COLUMNS = """
            SELECT id, trigger, status, backtest_run_id, strategy_id, shadow_opened, real_opened,
                   detail::text AS detail, note, error, started_at, finished_at,
                   outcome, progress_percent, progress_stage, progress_detail::text AS progress_detail, updated_at
            FROM okx_autopilot_run
            """;

    private static final org.springframework.jdbc.core.RowMapper<AutopilotRunRow> RUN_MAPPER =
            (ResultSet rs, int rowNum) -> new AutopilotRunRow(
                    rs.getLong("id"),
                    rs.getString("trigger"),
                    rs.getString("status"),
                    rs.getObject("backtest_run_id", Long.class),
                    rs.getObject("strategy_id", Long.class),
                    rs.getInt("shadow_opened"),
                    rs.getInt("real_opened"),
                    rs.getString("detail"),
                    rs.getString("note"),
                    rs.getString("error"),
                    rs.getObject("started_at", OffsetDateTime.class),
                    rs.getObject("finished_at", OffsetDateTime.class),
                    rs.getString("outcome"),
                    rs.getInt("progress_percent"),
                    rs.getString("progress_stage"),
                    rs.getString("progress_detail"),
                    rs.getObject("updated_at", OffsetDateTime.class));

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public AutopilotRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    // ---------------------------------------------------------------- 配置

    public Config findConfig() {
        List<Config> rows = jdbcTemplate.query("""
                SELECT enabled, interval_days, run_at, bar, coin_limit, combos, auto_promote, auto_shadow,
                       auto_real, max_real_orders, preset, updated_by, updated_at, param_ranges::text AS param_ranges
                FROM okx_autopilot_config WHERE id = 1
                """, (ResultSet rs, int rowNum) -> new Config(
                rs.getBoolean("enabled"),
                rs.getInt("interval_days"),
                rs.getString("run_at"),
                rs.getString("bar"),
                rs.getInt("coin_limit"),
                rs.getInt("combos"),
                rs.getBoolean("auto_promote"),
                rs.getBoolean("auto_shadow"),
                rs.getBoolean("auto_real"),
                rs.getInt("max_real_orders"),
                rs.getString("preset"),
                rs.getString("updated_by"),
                rs.getObject("updated_at", OffsetDateTime.class),
                parseParamRanges(rs.getString("param_ranges"))));
        return rows.isEmpty() ? Config.defaults() : rows.get(0);
    }

    public void saveConfig(Config config) {
        jdbcTemplate.update("""
                INSERT INTO okx_autopilot_config (id, enabled, interval_days, run_at, bar, coin_limit, combos,
                                                  auto_promote, auto_shadow, auto_real, max_real_orders, preset,
                                                  updated_by, param_ranges, updated_at)
                VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, now())
                ON CONFLICT (id) DO UPDATE SET
                    enabled = EXCLUDED.enabled,
                    interval_days = EXCLUDED.interval_days,
                    run_at = EXCLUDED.run_at,
                    bar = EXCLUDED.bar,
                    coin_limit = EXCLUDED.coin_limit,
                    combos = EXCLUDED.combos,
                    auto_promote = EXCLUDED.auto_promote,
                    auto_shadow = EXCLUDED.auto_shadow,
                    auto_real = EXCLUDED.auto_real,
                    max_real_orders = EXCLUDED.max_real_orders,
                    preset = EXCLUDED.preset,
                    updated_by = EXCLUDED.updated_by,
                    param_ranges = EXCLUDED.param_ranges,
                    updated_at = now()
                """, config.enabled(), config.intervalDays(), config.runAt(), config.bar(), config.coinLimit(),
                config.combos(), config.autoPromote(), config.autoShadow(), config.autoReal(),
                config.maxRealOrders(), config.preset(), config.updatedBy(), writeParamRanges(config.paramRanges()));
    }

    /** param_ranges（jsonb 文本）→ ParamRanges；空值或损坏返回 null（按预设内置范围处理，不让状态接口失败）。 */
    ParamRanges parseParamRanges(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(text, ParamRanges.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private String writeParamRanges(ParamRanges ranges) {
        if (ranges == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ranges);
        } catch (Exception ex) {
            throw new IllegalStateException("param_ranges 序列化失败", ex);
        }
    }

    // ---------------------------------------------------------------- 执行记录

    public long insertRun(String trigger) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO okx_autopilot_run (trigger, status) VALUES (?, 'RUNNING') RETURNING id
                """, Long.class, trigger);
        if (id == null) {
            throw new IllegalStateException("okx_autopilot_run insert returned no id");
        }
        return id;
    }

    public void attachBacktest(long id, long backtestRunId) {
        jdbcTemplate.update("UPDATE okx_autopilot_run SET backtest_run_id = ? WHERE id = ?", backtestRunId, id);
    }

    public void attachStrategy(long id, long strategyId) {
        jdbcTemplate.update("UPDATE okx_autopilot_run SET strategy_id = ? WHERE id = ?", strategyId, id);
    }

    public void finishRun(long id, String status, int shadowOpened, int realOpened, String detailJson, String note,
            String error) {
        jdbcTemplate.update("""
                UPDATE okx_autopilot_run
                SET status = ?, shadow_opened = ?, real_opened = ?, detail = ?::jsonb, note = ?, error = ?,
                    finished_at = now()
                WHERE id = ?
                """, status, shadowOpened, realOpened, detailJson, note, error, id);
    }

    /** 终态写入：带结果分类与 100% 进度；旧调用方走默认 outcome 推断。 */
    public void finishRun(long id, String status, int shadowOpened, int realOpened, String detailJson, String note,
            String error, String outcome) {
        jdbcTemplate.update("""
                UPDATE okx_autopilot_run
                SET status = ?, shadow_opened = ?, real_opened = ?, detail = ?::jsonb, note = ?, error = ?,
                    outcome = ?, progress_percent = 100, progress_stage = 'DONE', updated_at = now(), finished_at = now()
                WHERE id = ?
                """, status, shadowOpened, realOpened, detailJson, note, error, outcome, id);
    }

    /** 运行中刷新进度快照；同时推进 updated_at，供页面判断「是否停滞」。 */
    public void updateProgress(long id, int percent, String stage, String detailJson) {
        jdbcTemplate.update("""
                UPDATE okx_autopilot_run
                   SET progress_percent = ?, progress_stage = ?, progress_detail = ?::jsonb, updated_at = now()
                 WHERE id = ? AND status = 'RUNNING'
                """, Math.max(0, Math.min(100, percent)), stage, detailJson, id);
    }

    public String detailOf(long id) {
        List<String> rows = jdbcTemplate.queryForList(
                "SELECT detail::text FROM okx_autopilot_run WHERE id = ?", String.class, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AutopilotRunRow findRun(long id) {
        List<AutopilotRunRow> rows = jdbcTemplate.query(RUN_COLUMNS + " WHERE id = ?", RUN_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<AutopilotRunRow> listRuns(int limit, int offset) {
        return jdbcTemplate.query(RUN_COLUMNS + " ORDER BY id DESC LIMIT ? OFFSET ?", RUN_MAPPER, limit, offset);
    }

    public int countRuns() {
        Integer n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_autopilot_run", Integer.class);
        return n == null ? 0 : n;
    }

    /** 最近一条已结束（DONE/FAILED）的记录：排期基准。SKIPPED 不算，避免跳过推进排期。 */
    public AutopilotRunRow lastTerminalRun() {
        List<AutopilotRunRow> rows = jdbcTemplate.query(
                RUN_COLUMNS + " WHERE status IN ('DONE', 'FAILED') ORDER BY id DESC LIMIT 1", RUN_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AutopilotRunRow lastRun() {
        List<AutopilotRunRow> rows = jdbcTemplate.query(RUN_COLUMNS + " ORDER BY id DESC LIMIT 1", RUN_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean hasRunningRun() {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_autopilot_run WHERE status = 'RUNNING'", Integer.class);
        return n != null && n > 0;
    }

    /** 删掉所有<em>已结束</em>的执行记录，返回删掉的行数（RUNNING 保留：还有任务挂在上面）。 */
    public int deleteFinishedRuns() {
        return jdbcTemplate.update("DELETE FROM okx_autopilot_run WHERE status <> 'RUNNING'");
    }

    /** 进程重启恢复：遗留的 RUNNING 没有可续进度，标 FAILED 释放幂等位。 */
    public int markInterrupted(String error) {
        return jdbcTemplate.update("""
                UPDATE okx_autopilot_run
                SET status = 'FAILED', error = ?, finished_at = now()
                WHERE status = 'RUNNING'
                """, error);
    }

    /**
     * 当日（Asia/Shanghai 自然日）已下真实单名义合计：只认 LIVE_ORDER 开头的流水。
     *
     * <p>与 {@code okx.strategy.trading.max-daily-notional-usd} 对比，作为自动实盘的日额度闸门。</p>
     */
    public double realNotionalTodayUsd() {
        Double sum = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(notional_usd), 0)
                FROM okx_shadow_order
                WHERE reason LIKE 'LIVE_ORDER:%'
                  AND status = 'FILLED'
                  AND decided_at >= (date_trunc('day', now() AT TIME ZONE 'Asia/Shanghai')) AT TIME ZONE 'Asia/Shanghai'
                """, Double.class);
        return sum == null ? 0d : sum;
    }
}
