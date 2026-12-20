package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.okexalpha.domain.HealthCheckRow;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowAccountRow;
import com.okexalpha.domain.ShadowCashLedgerRow;
import com.okexalpha.domain.ShadowOrderRow;
import com.okexalpha.domain.ShadowPositionRow;

/**
 * 影子订单 / 影子持仓 / 组合快照 / 健康度体检的读写（阶段 C / P2、P3）。
 *
 * <p>全部为本地账本，不发真实订单。持仓与订单都按策略隔离，同一 (策略, 合约) 只开一个影子持仓。</p>
 */
@Repository
public class ShadowRepository {

    /** 行情新鲜度只看最近 7 天（-> 只扫最近的 chunk），足够判定「数据是否还在进」。 */
    private static final long LATEST_KLINE_WINDOW_MS = 7L * 24L * 3600_000L;
    /** 最新 K 线时间戳缓存 180 秒：健康检查（60s 一轮）与实盘门禁共用，冷查一次约 2 秒。 */
    private static final long LATEST_KLINE_CACHE_MS = 180_000L;

    private final JdbcTemplate jdbcTemplate;
    /** bar -> [tsMs, fetchedAtMs]；0 表示窗口内没有数据。 */
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> latestKlineCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public ShadowRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 影子引擎要处理的策略：mode=SHADOW 且状态为 CANDIDATE/PROMOTED。 */
    public record ShadowStrategyRow(long id, String name, String status, String paramsJson, String universeJson,
            Double capitalPerCoinUsd) {
    }

    private static final RowMapper<ShadowPositionRow> POSITION_MAPPER = (ResultSet rs, int rowNum) -> new ShadowPositionRow(
            rs.getLong("id"),
            (Long) rs.getObject("strategy_id", Long.class),
            rs.getString("inst_id"),
            rs.getString("side"),
            rs.getDouble("sz"),
            rs.getObject("entry_px", Double.class),
            rs.getObject("mark_px", Double.class),
            rs.getObject("notional_usd", Double.class),
            rs.getObject("unrealized_pnl", Double.class),
            rs.getObject("leverage", Double.class),
            rs.getObject("liq_px", Double.class),
            rs.getObject("margin_usd", Double.class),
            rs.getString("status"),
            rs.getObject("opened_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class),
            rs.getObject("closed_at", OffsetDateTime.class),
            rs.getString("owner_key"),
            rs.getObject("exit_px", Double.class),
            rs.getObject("realized_pnl_usd", Double.class),
            rs.getObject("gross_pnl_usd", Double.class),
            rs.getObject("fee_usd", Double.class),
            rs.getObject("funding_usd", Double.class),
            rs.getString("close_reason"),
            rs.getObject("layers_count", Integer.class),
            rs.getObject("reentry_blocked_until", OffsetDateTime.class));

    private static final String POSITION_COLUMNS = """
            SELECT id, strategy_id, inst_id, side, sz, entry_px, mark_px, notional_usd, unrealized_pnl, leverage,
                   liq_px, margin_usd, status, opened_at, updated_at, closed_at,
                   owner_key, exit_px, realized_pnl_usd, gross_pnl_usd, fee_usd, funding_usd,
                   close_reason, layers_count, reentry_blocked_until
            FROM okx_shadow_position
            """;

    private static final String ORDER_COLUMNS = """
            SELECT id, strategy_id, inst_id, side, ord_type, sz, px, notional_usd, status, reason, signal_ts_ms,
                   decided_at, trade_id, action, source, fee_usd, funding_usd, gross_pnl_usd, realized_pnl_usd,
                   client_order_id
            FROM okx_shadow_order
            """;

    private static final RowMapper<ShadowOrderRow> ORDER_MAPPER = (ResultSet rs, int rowNum) -> new ShadowOrderRow(
            rs.getLong("id"),
            (Long) rs.getObject("strategy_id", Long.class),
            rs.getString("inst_id"),
            rs.getString("side"),
            rs.getString("ord_type"),
            rs.getObject("sz", Double.class),
            rs.getObject("px", Double.class),
            rs.getObject("notional_usd", Double.class),
            rs.getString("status"),
            rs.getString("reason"),
            rs.getObject("signal_ts_ms", Long.class),
            rs.getObject("decided_at", OffsetDateTime.class),
            rs.getObject("trade_id", Long.class),
            rs.getString("action"),
            rs.getString("source"),
            rs.getObject("fee_usd", Double.class),
            rs.getObject("funding_usd", Double.class),
            rs.getObject("gross_pnl_usd", Double.class),
            rs.getObject("realized_pnl_usd", Double.class),
            rs.getString("client_order_id"));

    private static final RowMapper<HealthCheckRow> HEALTH_MAPPER = (ResultSet rs, int rowNum) -> new HealthCheckRow(
            rs.getLong("id"),
            rs.getObject("checked_at", OffsetDateTime.class),
            rs.getString("rule"),
            rs.getString("level"),
            rs.getString("scope"),
            rs.getString("inst_id"),
            rs.getString("message"),
            rs.getString("metric"));

    private static final RowMapper<PortfolioSnapshotRow> PORTFOLIO_MAPPER = (ResultSet rs, int rowNum) -> new PortfolioSnapshotRow(
            rs.getLong("id"),
            rs.getLong("ts_ms"),
            rs.getObject("equity_usd", Double.class),
            rs.getObject("available_usd", Double.class),
            rs.getObject("position_count", Integer.class),
            rs.getObject("gross_notional_usd", Double.class),
            rs.getObject("net_notional_usd", Double.class),
            rs.getObject("unrealized_pnl_usd", Double.class),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("initial_capital_usd", Double.class),
            rs.getObject("cash_usd", Double.class),
            rs.getObject("margin_used_usd", Double.class),
            rs.getObject("realized_pnl_usd", Double.class),
            rs.getObject("fees_usd", Double.class),
            rs.getObject("funding_usd", Double.class),
            rs.getObject("open_entry_fee_usd", Double.class));

    private static final String PORTFOLIO_COLUMNS = """
            SELECT id, ts_ms, equity_usd, available_usd, position_count, gross_notional_usd, net_notional_usd,
                   unrealized_pnl_usd, created_at, initial_capital_usd, cash_usd, margin_used_usd,
                   realized_pnl_usd, fees_usd, funding_usd, open_entry_fee_usd
            FROM okx_portfolio_snapshot
            """;

    // ---------------------------------------------------------------- 策略

    public List<ShadowStrategyRow> activeShadowStrategies() {
        return jdbcTemplate.query("""
                SELECT id, name, status, params::text AS params_json, universe::text AS universe_json,
                       capital_per_coin_usd
                FROM okx_strategy
                WHERE mode = 'SHADOW' AND status IN ('CANDIDATE', 'PROMOTED')
                ORDER BY id
                """, (ResultSet rs, int rowNum) -> new ShadowStrategyRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("status"),
                rs.getString("params_json"),
                rs.getString("universe_json"),
                rs.getObject("capital_per_coin_usd", Double.class)));
    }

    // ---------------------------------------------------------------- 持仓

    public List<ShadowPositionRow> openPositions() {
        return jdbcTemplate.query(POSITION_COLUMNS + " WHERE status = 'OPEN' ORDER BY id", POSITION_MAPPER);
    }

    public List<ShadowPositionRow> openPositions(long strategyId) {
        return jdbcTemplate.query(POSITION_COLUMNS + " WHERE status = 'OPEN' AND strategy_id = ? ORDER BY id",
                POSITION_MAPPER, strategyId);
    }

    /**
     * 手工复制开仓的持仓（strategy_id IS NULL）：不属于任何策略，由 tick 用 Trading 默认参数管理
     * （止盈/止损/强平/超时/逆势加仓都与策略持仓同一套逻辑）。
     */
    public List<ShadowPositionRow> manualOpenPositions() {
        return jdbcTemplate.query(POSITION_COLUMNS + " WHERE status = 'OPEN' AND strategy_id IS NULL ORDER BY id",
                POSITION_MAPPER);
    }

    public List<ShadowPositionRow> positions(String status, int limit, int offset) {
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(POSITION_COLUMNS + " ORDER BY id DESC LIMIT ? OFFSET ?", POSITION_MAPPER,
                    limit, offset);
        }
        return jdbcTemplate.query(POSITION_COLUMNS + " WHERE status = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                POSITION_MAPPER, status, limit, offset);
    }

    public ShadowPositionRow findPosition(long id) {
        List<ShadowPositionRow> rows = jdbcTemplate.query(POSITION_COLUMNS + " WHERE id = ?", POSITION_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long countOpenPositions() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_shadow_position WHERE status = 'OPEN'", Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 全部开放影子持仓的已用保证金合计（+ 每一层的名义敞口），用于「共享账户」闸门。
     *
     * <p>策略层原先各自只看自己的 {@code accountCapitalUsd}：4 个币各给 3385U 权益，合计 13.5K，
     * 而真实账户只有 942U —— 每个币单独看都"开得出来"，一起看就超配。这道求和就是补上这一层。</p>
     */
    public double totalOpenMargin() {
        Double sum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(sum(margin_usd), 0) FROM okx_shadow_position WHERE status = 'OPEN'", Double.class);
        return sum == null ? 0d : sum;
    }

    /** 活跃策略声明的每币资金之和：真实账户读不到时的权益兜底（配置口径，不是市场口径）。 */
    public double configuredCapitalSum() {
        Double sum = jdbcTemplate.queryForObject("""
                SELECT COALESCE(sum(capital_per_coin_usd), 0) FROM okx_strategy
                WHERE mode = 'SHADOW' AND status IN ('CANDIDATE', 'PROMOTED') AND capital_per_coin_usd > 0
                """, Double.class);
        return sum == null ? 0d : sum;
    }

    /**
     * 该策略在**这个合约上**已平仓仓位的累计盈亏（平仓时已扣手续费与资金费）。
     *
     * <p>加仓闸门把它并进可用权益：亏过钱的账户不该继续放大名义。按合约分组是为了与回测严格同口径——
     * 回测的每个币是一条独立的 {@code Sim}（自己的账户权益与已实现盈亏），手工持仓（strategy_id 为空）算 0。</p>
     */
    public double realizedPnl(Long strategyId, String instId) {
        if (strategyId == null || instId == null) {
            return 0d;
        }
        Double sum = jdbcTemplate.queryForObject("""
                SELECT COALESCE(sum(realized_pnl_usd), 0) FROM okx_shadow_position
                WHERE strategy_id = ? AND inst_id = ? AND status = 'CLOSED'
                """, Double.class, strategyId, instId);
        return sum == null ? 0d : sum;
    }

    /**
     * 影子账本累计盈亏（全部策略 + 手工持仓）。
     *
     * <p>口径与订单中心一致：表里没有 realized 列，平仓时已实现盈亏写进 {@code unrealized_pnl}，
     * 所以 CLOSED 行求和即已实现、OPEN 行求和即浮动，两者相加才是总盈亏。注意 equity 只含
     * 保证金 + 浮盈，不含已实现，因此这里不是"账户收益"，只能叫账本累计。</p>
     */
    public record PnlSummary(double realizedPnlUsd, double unrealizedPnlUsd, double totalPnlUsd,
            int closedPositions) {

        public static final PnlSummary EMPTY = new PnlSummary(0d, 0d, 0d, 0);
    }

    public PnlSummary pnlSummary() {
        return jdbcTemplate.queryForObject("""
                SELECT coalesce(sum(realized_pnl_usd) FILTER (WHERE status = 'CLOSED'), 0) AS realized,
                       coalesce(sum(unrealized_pnl) FILTER (WHERE status = 'OPEN'), 0) AS unrealized,
                       count(*) FILTER (WHERE status = 'CLOSED') AS closed_cnt
                FROM okx_shadow_position
                """, (rs, rowNum) -> new PnlSummary(
                        rs.getDouble("realized"), rs.getDouble("unrealized"),
                        rs.getDouble("realized") + rs.getDouble("unrealized"),
                        rs.getInt("closed_cnt")));
    }

    public long insertPosition(Long strategyId, String instId, String side, double sz, double entryPx, double markPx,
            double notionalUsd, double unrealizedPnl, double leverage, double liqPx, double marginUsd) {
        return insertPosition(strategyId, instId, side, sz, entryPx, markPx, notionalUsd, unrealizedPnl, leverage,
                liqPx, marginUsd, null);
    }

    /**
     * 同上，并记录策略参数指纹（{@code param_fingerprint}，见迁移 026）。
     *
     * <p>指纹为 null 的行不参与去重（历史行与手工复制开仓）。</p>
     */
    public long insertPosition(Long strategyId, String instId, String side, double sz, double entryPx, double markPx,
            double notionalUsd, double unrealizedPnl, double leverage, double liqPx, double marginUsd,
            String paramFingerprint) {
        return insertPosition(strategyId, instId, side, sz, entryPx, markPx, notionalUsd, unrealizedPnl, leverage,
                liqPx, marginUsd, paramFingerprint,
                strategyId == null ? "manual" : "strategy:" + strategyId, 0d);
    }

    /** 带 owner_key 与开仓手续费的持仓插入（新账本用）。 */
    public long insertPosition(Long strategyId, String instId, String side, double sz, double entryPx, double markPx,
            double notionalUsd, double unrealizedPnl, double leverage, double liqPx, double marginUsd,
            String paramFingerprint, String ownerKey, double feeUsd) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO okx_shadow_position (
                    strategy_id, inst_id, side, sz, entry_px, mark_px, notional_usd, unrealized_pnl, leverage,
                    liq_px, margin_usd, param_fingerprint, owner_key, fee_usd, funding_usd, realized_pnl_usd,
                    gross_pnl_usd, layers_count, status, opened_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, 1, 'OPEN', now(), now())
                RETURNING id
                """, Long.class, strategyId, instId, side, sz, entryPx, markPx, notionalUsd, unrealizedPnl,
                leverage, liqPx, marginUsd, paramFingerprint, ownerKey, feeUsd);
        if (id == null) {
            throw new IllegalStateException("insert okx_shadow_position returned no id");
        }
        return id;
    }

    /**
     * 当前全部 OPEN 影子持仓的「币|方向|参数指纹」键集合（指纹为空的旧行不计）。
     *
     * <p>影子引擎每轮开头取一次，用于同一轮内跨策略去重：参数逐字相同的两个策略
     * 不应该在同一个币上各记一份样本。</p>
     */
    public List<String> openFingerprintKeys() {
        return jdbcTemplate.query("""
                SELECT inst_id || '|' || side || '|' || param_fingerprint AS k
                FROM okx_shadow_position
                WHERE status = 'OPEN' AND param_fingerprint IS NOT NULL
                """, (rs, rowNum) -> rs.getString("k"));
    }

    /** 更新持仓（加仓后重算均价/张数/名义/保证金/强平价，或仅刷新标记价与浮盈）。 */
    public void updatePosition(long id, double sz, double entryPx, double markPx, double unrealizedPnl,
            double notionalUsd, double marginUsd, double liqPx) {
        jdbcTemplate.update("""
                UPDATE okx_shadow_position
                SET sz = ?, entry_px = ?, mark_px = ?, unrealized_pnl = ?, notional_usd = ?, margin_usd = ?,
                    liq_px = ?, updated_at = now()
                WHERE id = ?
                """, sz, entryPx, markPx, unrealizedPnl, notionalUsd, marginUsd, liqPx, id);
    }

    public void markPosition(long id, double markPx, double unrealizedPnl) {
        jdbcTemplate.update(
                "UPDATE okx_shadow_position SET mark_px = ?, unrealized_pnl = ?, updated_at = now() WHERE id = ?",
                markPx, unrealizedPnl, id);
    }

    public void closePosition(long id, double markPx, double unrealizedPnl) {
        jdbcTemplate.update("""
                UPDATE okx_shadow_position
                SET mark_px = ?, unrealized_pnl = ?, status = 'CLOSED', closed_at = now(), updated_at = now()
                WHERE id = ?
                """, markPx, unrealizedPnl, id);
    }

    /** 加仓后更新持仓并累计手续费/层数。 */
    public void updatePositionAfterLayer(long id, double sz, double entryPx, double markPx, double unrealizedPnl,
            double notionalUsd, double marginUsd, double liqPx, int layersCount, double feeUsd) {
        jdbcTemplate.update("""
                UPDATE okx_shadow_position
                SET sz = ?, entry_px = ?, mark_px = ?, unrealized_pnl = ?, notional_usd = ?, margin_usd = ?,
                    liq_px = ?, layers_count = ?, fee_usd = ?, updated_at = now()
                WHERE id = ?
                """, sz, entryPx, markPx, unrealizedPnl, notionalUsd, marginUsd, liqPx, layersCount, feeUsd, id);
    }

    /** 平仓写回交易回合的全部结算字段（已实现盈亏、毛盈亏、手续费、资金费、平仓原因、冷却截止）。 */
    public void closePositionFull(long id, double exitPx, double markPx, double grossPnlUsd, double feeUsd,
            double fundingUsd, double realizedPnlUsd, String closeReason, OffsetDateTime reentryBlockedUntil) {
        jdbcTemplate.update("""
                UPDATE okx_shadow_position
                SET exit_px = ?, mark_px = ?, unrealized_pnl = 0, gross_pnl_usd = ?, fee_usd = ?, funding_usd = ?,
                    realized_pnl_usd = ?, close_reason = ?, reentry_blocked_until = ?, status = 'CLOSED',
                    closed_at = now(), updated_at = now()
                WHERE id = ?
                """, exitPx, markPx, grossPnlUsd, feeUsd, fundingUsd, realizedPnlUsd, closeReason,
                reentryBlockedUntil, id);
    }

    public void updatePositionFee(long id, double feeUsd) {
        jdbcTemplate.update("UPDATE okx_shadow_position SET fee_usd = ?, updated_at = now() WHERE id = ?", feeUsd, id);
    }

    public void updatePositionLayers(long id, int layersCount) {
        jdbcTemplate.update("UPDATE okx_shadow_position SET layers_count = ?, updated_at = now() WHERE id = ?",
                layersCount, id);
    }

    // ---------------------------------------------------------------- 订单

    public long insertOrder(Long strategyId, String instId, String side, String ordType, double sz, double px,
            double notionalUsd, String status, String reason, Long signalTsMs) {
        boolean liveAudit = reason != null && reason.startsWith("LIVE_ORDER");
        return insertOrderFull(strategyId, instId, side, ordType, sz, px, notionalUsd, status, reason, signalTsMs,
                null, actionOf(reason), liveAudit ? "LIVE_AUDIT" : "SHADOW", null, null, null, null, null);
    }

    /** 动作/成交订单完整插入（新账本用）。 */
    public long insertOrderFull(Long strategyId, String instId, String side, String ordType, double sz, double px,
            double notionalUsd, String status, String reason, Long signalTsMs, Long tradeId, String action,
            String source, Double feeUsd, Double fundingUsd, Double grossPnlUsd, Double realizedPnlUsd,
            String clientOrderId) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO okx_shadow_order (
                    strategy_id, inst_id, side, ord_type, sz, px, notional_usd, status, reason, signal_ts_ms,
                    decided_at, trade_id, action, source, fee_usd, funding_usd, gross_pnl_usd, realized_pnl_usd,
                    client_order_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, strategyId, instId, side, ordType, sz, px, notionalUsd, status, reason, signalTsMs,
                tradeId, action, source, feeUsd, fundingUsd, grossPnlUsd, realizedPnlUsd, clientOrderId);
        if (id == null) {
            throw new IllegalStateException("insert okx_shadow_order returned no id");
        }
        return id;
    }

    public static String actionOf(String reason) {
        if (reason == null) return "OTHER";
        if (reason.startsWith("LIVE_ORDER")) return "LIVE_ORDER";
        return switch (reason) {
            case "OPEN", "COPY_OPEN" -> "OPEN";
            case "LAYER" -> "ADD";
            case "TP", "SL", "LIQUIDATION", "TIMEOUT", "MANUAL_CLOSE", "CLOSE_ALL" -> "CLOSE";
            default -> "OTHER";
        };
    }

    public List<ShadowOrderRow> orders(String status, String instId, int limit, int offset) {
        StringBuilder sql = new StringBuilder(ORDER_COLUMNS + " WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        if (instId != null && !instId.isBlank()) {
            sql.append(" AND inst_id = ?");
            args.add(instId);
        }
        sql.append(" ORDER BY id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbcTemplate.query(sql.toString(), ORDER_MAPPER, args.toArray());
    }

    /** 账户页：某策略的订单（status 为空表示全部状态）。 */
    public List<ShadowOrderRow> ordersByStrategy(long strategyId, String status, int limit, int offset) {
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(ORDER_COLUMNS + " WHERE strategy_id = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                    ORDER_MAPPER, strategyId, limit, offset);
        }
        return jdbcTemplate.query(ORDER_COLUMNS
                + " WHERE strategy_id = ? AND status = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                ORDER_MAPPER, strategyId, status.trim().toUpperCase(java.util.Locale.ROOT), limit, offset);
    }

    /** 账户页：某策略的持仓（status=OPEN/CLOSED，空表示全部）。 */
    public List<ShadowPositionRow> positionsByStrategy(long strategyId, String status, int limit, int offset) {
        if (status == null || status.isBlank()) {
            return jdbcTemplate.query(POSITION_COLUMNS + " WHERE strategy_id = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                    POSITION_MAPPER, strategyId, limit, offset);
        }
        return jdbcTemplate.query(POSITION_COLUMNS
                + " WHERE strategy_id = ? AND status = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                POSITION_MAPPER, strategyId, status.trim().toUpperCase(java.util.Locale.ROOT), limit, offset);
    }

    /**
     * 某策略某合约<b>当前这笔持仓</b>已成交的加仓层数（OPEN + LAYER 订单数）。
     *
     * <p>必须带上 {@code since}（持仓 opened_at）：早期实现不带时间窗，历史所有平仓的 LAYER 订单都会累加，
     * 几笔交易之后 {@code layers} 恒等于 maxLayers，马丁加仓直接失效。</p>
     */
    public int countLayers(Long strategyId, String instId, OffsetDateTime since) {
        StringBuilder sql = new StringBuilder("""
                SELECT count(*) FROM okx_shadow_order
                WHERE inst_id = ? AND status = 'FILLED' AND reason IN ('OPEN', 'LAYER')
                  AND (?::bigint IS NULL OR strategy_id = ?::bigint)
                """);
        List<Object> args = new java.util.ArrayList<>(3);
        args.add(instId);
        args.add(strategyId);
        args.add(strategyId);
        if (since != null) {
            sql.append(" AND decided_at >= ?");
            args.add(since);
        }
        Integer count = jdbcTemplate.queryForObject(sql.toString(), Integer.class, args.toArray());
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- 最小下单量

    public MinOrderRow findMinOrder(String instId) {
        List<MinOrderRow> rows = jdbcTemplate.query("""
                SELECT inst_id, inst_type, settle_ccy, ct_val, ct_val_ccy, ct_mult, lot_sz, min_sz, tick_sz, ref_px,
                       notional_per_contract_usd, min_notional_usd, min_lots, tradable, note
                FROM okx_min_order WHERE inst_id = ?
                """, (ResultSet rs, int rowNum) -> new MinOrderRow(
                rs.getString("inst_id"),
                rs.getString("inst_type"),
                rs.getString("settle_ccy"),
                rs.getObject("ct_val", Double.class),
                rs.getString("ct_val_ccy"),
                rs.getObject("ct_mult", Double.class),
                rs.getObject("lot_sz", Double.class),
                rs.getObject("min_sz", Double.class),
                rs.getObject("tick_sz", Double.class),
                rs.getObject("ref_px", Double.class),
                rs.getObject("notional_per_contract_usd", Double.class),
                rs.getObject("min_notional_usd", Double.class),
                rs.getObject("min_lots", Double.class),
                rs.getBoolean("tradable"),
                rs.getString("note")), instId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- 组合快照

    public void insertPortfolio(long tsMs, double equityUsd, double availableUsd, int positionCount,
            double grossNotionalUsd, double netNotionalUsd, double unrealizedPnlUsd, String detailJson) {
        insertPortfolioFull(tsMs, equityUsd, availableUsd, positionCount, grossNotionalUsd, netNotionalUsd,
                unrealizedPnlUsd, detailJson, null, null, null, null, null, null, null);
    }

    public void insertPortfolioFull(long tsMs, double equityUsd, double availableUsd, int positionCount,
            double grossNotionalUsd, double netNotionalUsd, double unrealizedPnlUsd, String detailJson,
            Double initialCapitalUsd, Double cashUsd, Double marginUsedUsd, Double realizedPnlUsd, Double feesUsd,
            Double fundingUsd, Double openEntryFeeUsd) {
        jdbcTemplate.update("""
                INSERT INTO okx_portfolio_snapshot (
                    ts_ms, equity_usd, available_usd, position_count, gross_notional_usd, net_notional_usd,
                    unrealized_pnl_usd, detail, initial_capital_usd, cash_usd, margin_used_usd, realized_pnl_usd,
                    fees_usd, funding_usd, open_entry_fee_usd
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (ts_ms) DO NOTHING
                """, tsMs, equityUsd, availableUsd, positionCount, grossNotionalUsd, netNotionalUsd,
                unrealizedPnlUsd, detailJson, initialCapitalUsd, cashUsd, marginUsedUsd, realizedPnlUsd, feesUsd,
                fundingUsd, openEntryFeeUsd);
    }

    public List<PortfolioSnapshotRow> portfolio(int limit, int offset) {
        return jdbcTemplate.query(PORTFOLIO_COLUMNS + " ORDER BY ts_ms DESC LIMIT ? OFFSET ?",
                PORTFOLIO_MAPPER, limit, offset);
    }

    public PortfolioSnapshotRow latestPortfolio() {
        List<PortfolioSnapshotRow> rows = jdbcTemplate.query(
                PORTFOLIO_COLUMNS + " ORDER BY ts_ms DESC LIMIT 1", PORTFOLIO_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<PortfolioSnapshotRow> portfolioRange(long fromMs, long toMs) {
        return jdbcTemplate.query(PORTFOLIO_COLUMNS
                + " WHERE ts_ms >= ? AND ts_ms <= ? ORDER BY ts_ms ASC", PORTFOLIO_MAPPER, fromMs, toMs);
    }

    // ---------------------------------------------------------------- 健康度

    public void insertHealth(java.time.OffsetDateTime checkedAt, String rule, String level, String scope,
            String instId, String message, String metricJson) {
        jdbcTemplate.update("""
                INSERT INTO okx_health_check (checked_at, rule, level, scope, inst_id, message, metric)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, checkedAt, rule, level, scope, instId, message, metricJson);
    }

    /**
     * 写入一条带 V3 维度信息的体检结论。
     *
     * <p>老的 7 参 {@link #insertHealth} 保留给既有测试与旧调用点（签名被单测 verify 钉住）；
     * 新链路走这里，多写 object_kind / object_id / k_value / p_value / blocking / confirmation_count，
     * 门禁与前端「按币 / 按机器人」都靠这几列区分对象与等级。</p>
     */
    public void insertHealthDetail(java.time.OffsetDateTime checkedAt, String rule, String level, String scope,
            String instId, String message, String metricJson, String objectKind, String objectId, Double kValue,
            Double pValue, boolean blocking, int confirmationCount) {
        jdbcTemplate.update("""
                INSERT INTO okx_health_check (checked_at, rule, level, scope, inst_id, message, metric,
                    object_kind, object_id, k_value, p_value, blocking, confirmation_count)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?)
                """, checkedAt, rule, level, scope, instId, message, metricJson, objectKind, objectId, kValue,
                pValue, blocking, confirmationCount);
    }

    public List<HealthCheckRow> healthChecks(String level, int limit, int offset) {
        if (level == null || level.isBlank()) {
            return jdbcTemplate.query("""
                    SELECT id, checked_at, rule, level, scope, inst_id, message, metric::text AS metric
                    FROM okx_health_check ORDER BY id DESC LIMIT ? OFFSET ?
                    """, HEALTH_MAPPER, limit, offset);
        }
        return jdbcTemplate.query("""
                SELECT id, checked_at, rule, level, scope, inst_id, message, metric::text AS metric
                FROM okx_health_check WHERE level = ? ORDER BY id DESC LIMIT ? OFFSET ?
                """, HEALTH_MAPPER, level, limit, offset);
    }

    /** 最近一轮（同一 checked_at 批次）的结论。 */
    public List<HealthCheckRow> latestHealthChecks() {
        return jdbcTemplate.query("""
                SELECT id, checked_at, rule, level, scope, inst_id, message, metric::text AS metric
                FROM okx_health_check
                WHERE checked_at = (SELECT max(checked_at) FROM okx_health_check)
                ORDER BY CASE level WHEN 'FAIL' THEN 0 WHEN 'WARN' THEN 1 ELSE 2 END, rule
                """, HEALTH_MAPPER);
    }

    // ---------------------------------------------------------------- 参考数据

    public Double latestFundingRate(String instId) {
        List<Double> rows = jdbcTemplate.queryForList(
                "SELECT funding_rate FROM okx_funding_rate WHERE inst_id = ? ORDER BY funding_time_ms DESC LIMIT 1",
                Double.class, instId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 该周期最新一根 K 线的时间戳（行情新鲜度探针）。
     *
     * <p>okx_kline 是 3 亿行级的 hypertable，而 {@code WHERE bar = ?} 没有 inst_id 前缀，走不了
     * {@code pk (kline_type, inst_id, bar, ts_ms)} 也走不了 {@code (inst_id, bar, kline_type, ts_ms DESC)}，
     * 实测一次 max() 全表并行扫要 33 秒；健康检查每 60 秒问一次，等于把库按在地上摩擦。</p>
     *
     * <p>这里加 {@code ts_ms} 下界：ts_ms 是 hypertable 的分区列，带下界后 TimescaleDB 只扫窗口内的
     * chunk（chunk_time_interval = 7 天）；再叠一层 60 秒缓存，让健康检查 / 实盘门禁共用同一次查询。</p>
     */
    public Long latestKlineTs(String bar) {
        long now = System.currentTimeMillis();
        long[] cached = latestKlineCache.get(bar);
        if (cached != null && now - cached[1] < LATEST_KLINE_CACHE_MS) {
            return cached[0] > 0L ? cached[0] : null;
        }
        // 7 天窗口：比健康检查的 2 小时超时阈值宽，行情真断了仍能拿到旧值来判定「多久没更新」。
        Long ts = jdbcTemplate.queryForObject(
                "SELECT max(ts_ms) FROM okx_kline WHERE bar = ? AND ts_ms >= ?", Long.class, bar,
                now - LATEST_KLINE_WINDOW_MS);
        latestKlineCache.put(bar, new long[] {ts == null ? 0L : ts, now});
        return ts;
    }

    /** 最近 N 分钟 API 成功/失败计数。 */
    public long[] apiOutcomeCounts(int minutes) {
        return jdbcTemplate.query("""
                SELECT count(*) AS total,
                       count(*) FILTER (WHERE okx_code IS NOT NULL AND okx_code <> '0') + count(*) FILTER (WHERE http_status >= 400) AS failed
                FROM okx_api_call_log WHERE requested_at > now() - (? || ' minutes')::interval
                """, rs -> {
            if (!rs.next()) {
                return new long[] {0L, 0L};
            }
            return new long[] {rs.getLong("total"), rs.getLong("failed")};
        }, String.valueOf(minutes));
    }

    /**
     * 接口调用按端点组拆开的成功/失败计数（60 分钟窗口）：[行情总数, 行情失败, 交易总数, 交易失败]。
     *
     * <p>为什么必须拆组：行情接口偶尔抽风不该阻断下单，交易接口失败才是真危险。合成一个总数会让
     * 任意一侧的抖动都顶到阈值上——那正是「误杀」的典型来源。</p>
     */
    public long[] apiOutcomeCountsByGroup(int minutes) {
        return jdbcTemplate.query("""
                SELECT
                  count(*) FILTER (WHERE endpoint LIKE '/api/v5/market/%' OR endpoint LIKE '/api/v5/public/%') AS market_total,
                  count(*) FILTER (WHERE (endpoint LIKE '/api/v5/market/%' OR endpoint LIKE '/api/v5/public/%')
                                     AND ((okx_code IS NOT NULL AND okx_code <> '0') OR http_status >= 400)) AS market_failed,
                  count(*) FILTER (WHERE endpoint LIKE '/api/v5/trade/%' OR endpoint LIKE '/api/v5/account/%'
                                     OR endpoint LIKE '/api/v5/tradingBot/%') AS trade_total,
                  count(*) FILTER (WHERE (endpoint LIKE '/api/v5/trade/%' OR endpoint LIKE '/api/v5/account/%'
                                      OR endpoint LIKE '/api/v5/tradingBot/%')
                                     AND ((okx_code IS NOT NULL AND okx_code <> '0') OR http_status >= 400)) AS trade_failed
                FROM okx_api_call_log WHERE requested_at > now() - (? || ' minutes')::interval
                """, rs -> {
            if (!rs.next()) {
                return new long[] {0L, 0L, 0L, 0L};
            }
            return new long[] {rs.getLong("market_total"), rs.getLong("market_failed"),
                    rs.getLong("trade_total"), rs.getLong("trade_failed")};
        }, String.valueOf(minutes));
    }

    /** 组合层权益统计：窗口内最新权益、峰值权益、最新未实现盈亏。 */
    public record EquityStats(double latestEquityUsd, double peakEquityUsd, double latestUnrealizedPnlUsd,
            long latestTsMs) {
        static EquityStats empty() {
            return new EquityStats(0d, 0d, 0d, 0L);
        }
    }

    /**
     * 取回撤判定需要的权益统计。
     *
     * <p>峰值的窗口是 30 天而不是全历史：太长的窗口会让「曾经的高点」永远压在头上，账户刚入金后的
     * 正常回撤也会被判成重大回撤。出入金污染由调用方再用「未实现盈亏是否为负」二次过滤。</p>
     */
    public EquityStats portfolioEquityStats(long nowMs) {
        long since = nowMs - 30L * 24L * 3600_000L;
        return jdbcTemplate.query("""
                SELECT coalesce(max(equity_usd), 0) AS peak,
                       coalesce(max(equity_usd) FILTER (WHERE ts_ms = (SELECT max(ts_ms) FROM okx_portfolio_snapshot
                                                                      WHERE ts_ms >= ?)), 0) AS latest_equity,
                       coalesce(max(unrealized_pnl_usd) FILTER (WHERE ts_ms = (SELECT max(ts_ms) FROM okx_portfolio_snapshot
                                                                             WHERE ts_ms >= ?)), 0) AS latest_upnl,
                       coalesce(max(ts_ms) FILTER (WHERE ts_ms = (SELECT max(ts_ms) FROM okx_portfolio_snapshot
                                                                 WHERE ts_ms >= ?)), 0) AS latest_ts
                FROM okx_portfolio_snapshot WHERE ts_ms >= ?
                """, rs -> {
            if (!rs.next()) {
                return EquityStats.empty();
            }
            return new EquityStats(rs.getDouble("latest_equity"), rs.getDouble("peak"),
                    rs.getDouble("latest_upnl"), rs.getLong("latest_ts"));
        }, since, since, since, since);
    }

    /** 记录一条实盘账户权益快照（回撤判据专用；与影子账本的 okx_portfolio_snapshot 分开存放）。 */
    public void recordAccountEquity(long tsMs, double equityUsd, double availableUsd, int positionCount) {
        jdbcTemplate.update("""
                INSERT INTO okx_account_equity_snapshot (ts_ms, equity_usd, available_usd, position_count)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (ts_ms) DO UPDATE SET equity_usd = EXCLUDED.equity_usd,
                    available_usd = EXCLUDED.available_usd, position_count = EXCLUDED.position_count
                """, tsMs, equityUsd, availableUsd, positionCount);
    }

    /** 实盘账户权益的 30 天统计：峰值与最新值来自同一张实盘快照表，不混入影子账本。 */
    public EquityStats accountEquityStats(long nowMs) {
        long since = nowMs - 30L * 24L * 3600_000L;
        return jdbcTemplate.query("""
                SELECT coalesce(max(equity_usd), 0) AS peak,
                       coalesce(max(equity_usd) FILTER (WHERE ts_ms = (SELECT max(ts_ms) FROM okx_account_equity_snapshot
                                                                      WHERE ts_ms >= ?)), 0) AS latest_equity,
                       coalesce(max(ts_ms) FILTER (WHERE ts_ms = (SELECT max(ts_ms) FROM okx_account_equity_snapshot
                                                                  WHERE ts_ms >= ?)), 0) AS latest_ts
                FROM okx_account_equity_snapshot WHERE ts_ms >= ?
                """, rs -> {
            if (!rs.next()) {
                return EquityStats.empty();
            }
            return new EquityStats(rs.getDouble("latest_equity"), rs.getDouble("peak"), 0d,
                    rs.getLong("latest_ts"));
        }, since, since, since);
    }

    public long countRunningBackfills() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_backfill_job WHERE status = 'RUNNING'", Long.class);
        return count == null ? 0L : count;
    }

    // ---------------------------------------------------------------- 实盘门禁（阶段 C / P4）

    /** [sinceMs, now] 内影子账本累计成交的名义金额（影子引擎分币预算用）。 */
    public double filledNotionalSince(long sinceMs) {
        Double sum = jdbcTemplate.queryForObject("""
                SELECT coalesce(sum(notional_usd), 0) FROM okx_shadow_order
                WHERE status = 'FILLED' AND signal_ts_ms >= ?
                """, Double.class, sinceMs);
        return sum == null ? 0d : sum;
    }

    /**
     * [sinceMs, now] 内<b>真实下单</b>的累计名义金额（实盘每日上限用）。
     *
     * <p>只认 reason = 'LIVE_ORDER:*' 的行：影子账本一天能滚出几千 U 名义，混进来会把实盘日额度吃满；
     * 反过来真实单若也记进影子口径，两个额度互相污染，谁都算不准。</p>
     */
    public double realNotionalSince(long sinceMs) {
        Double sum = jdbcTemplate.queryForObject("""
                SELECT coalesce(sum(notional_usd), 0) FROM okx_shadow_order
                WHERE status = 'FILLED' AND reason LIKE 'LIVE_ORDER%' AND signal_ts_ms >= ?
                """, Double.class, sinceMs);
        return sum == null ? 0d : sum;
    }

    /** 最近一轮体检里 FAIL 级结论的条数（0 表示全绿）。 */
    public long latestHealthFailCount() {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM okx_health_check
                WHERE level = 'FAIL' AND checked_at = (SELECT max(checked_at) FROM okx_health_check)
                """, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 最近一轮体检里<b>会阻断下单</b>的条数。
     *
     * <p>与 {@link #latestHealthFailCount()} 的区别：这里只数 {@code blocking = true} 的行，也就是
     * 「可信数据 + 已确认 + 该规则被标记为阻断」的 CRITICAL。新币样本不足、单轮抖动、被 pin 抑制的
     * 结论都会留在 FAIL/WARN 里展示，但不会进这个计数——门禁读的是它，不是 FAIL 总数。</p>
     */
    public long latestBlockingCriticalCount() {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM okx_health_check
                WHERE blocking = true AND level = 'FAIL'
                  AND checked_at = (SELECT max(checked_at) FROM okx_health_check)
                """, Long.class);
        return count == null ? 0L : count;
    }

    /**
     * 按天清理体检明细，只保留最近 {@code keepDays} 天。
     *
     * <p>体检明细是「谁在什么时候因为什么被判了几级」的流水，写入量按对象数增长（V3 每轮数百行、
     * 60 秒一轮≈一天 40 万行），但它的价值随时间指数衰减——只为回答「最近这轮怎么了」。
     * 不清理的话表会以每天 1GB 量级膨胀，最终拖垮 {@code max(checked_at)} 这类全表聚合，
     * 而那正是门禁每轮都要跑的查询。</p>
     *
     * <p>只删明细，不动 {@code okx_health_state}（跨轮状态）与 {@code okx_health_verdict}（判定账本）——
     * 那两张是「结论」，本表是「过程」。删过程不能影响结论。</p>
     *
     * @return 实际删除的行数
     */
    public long purgeHealthChecks(int keepDays) {
        int days = Math.max(1, keepDays);
        return jdbcTemplate.update("DELETE FROM okx_health_check WHERE checked_at < now() - (? || ' days')::interval",
                days);
    }

    /**
     * 分批清理 API 调用日志，只保留最近 {@code keepDays} 天。
     *
     * <p>这张表是「每次上游调用一行」的纯追加流水，只服务限流与成功率统计（窗口是分钟级），
     * 却一直没有人清理——2026-12-02 实测 338 万行 / 606 MB，日增约 12 万行。</p>
     *
     * <p>为什么用子查询 LIMIT 而不是一条 DELETE：无索引列上的大 DELETE 会锁大量行、
     * 一次产生几十万死元组，反而让 autovacuum 追不上。分批后每批都是短事务。</p>
     *
     * @return 本批实际删除的行数（&lt; limit 表示已经删到头）
     */
    public int purgeApiCallLog(int keepDays, int limit) {
        int days = Math.max(1, keepDays);
        int batch = Math.max(1, limit);
        return jdbcTemplate.update("""
                DELETE FROM okx_api_call_log
                 WHERE id IN (SELECT id FROM okx_api_call_log
                               WHERE requested_at < now() - (? || ' days')::interval
                               ORDER BY requested_at LIMIT ?)
                """, days, batch);
    }

    /**
     * 分批清理组合快照，只保留最近 {@code keepDays} 天。
     *
     * <p>快照按分钟级采样（detail 是 4 KB 的 JSON），是页面上「权益曲线」的数据源；
     * 曲线只被 LIMIT 取最近若干点，超出季度范围的行没有读者。</p>
     *
     * @return 本批实际删除的行数
     */
    public int purgePortfolioSnapshots(int keepDays, int limit) {
        int days = Math.max(1, keepDays);
        int batch = Math.max(1, limit);
        return jdbcTemplate.update("""
                DELETE FROM okx_portfolio_snapshot
                 WHERE id IN (SELECT id FROM okx_portfolio_snapshot
                               WHERE ts_ms < (extract(epoch FROM now())::bigint * 1000
                                              - ?::bigint * 86400000)
                               ORDER BY ts_ms LIMIT ?)
                """, days, batch);
    }

    /** 最近一轮体检里 WARN 级结论的条数。 */
    public long latestHealthWarnCount() {
        Long count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM okx_health_check
                WHERE level = 'WARN' AND checked_at = (SELECT max(checked_at) FROM okx_health_check)
                """, Long.class);
        return count == null ? 0L : count;
    }

    // ---------------------------------------------------------------- 账本重建（清空）

    /** 清空前的账本快照，用于确认「删掉的是哪些数据」而不是盲删。 */
    public record LedgerCounts(long positions, long openPositions, long orders, long realOrders, long healthChecks,
            long portfolioSnapshots) {
    }

    public LedgerCounts ledgerCounts() {
        return new LedgerCounts(count("okx_shadow_position"), countOpenPositions(), count("okx_shadow_order"),
                realOrderCount(), count("okx_health_check"), count("okx_portfolio_snapshot"));
    }

    private long count(String table) {
        Long value = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return value == null ? 0L : value;
    }

    /** 真实下单流水条数（reason = 'LIVE_ORDER:*'）。清账本时这些行不跟随影子行情删除。 */
    public long realOrderCount() {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM okx_shadow_order WHERE reason LIKE 'LIVE_ORDER%'", Long.class);
        return value == null ? 0L : value;
    }

    /**
     * 清空影子行情账本：删除全部<b>影子</b>订单、全部持仓、体检结论与组合快照。
     *
     * <p>为什么这批数据要一起删：盈亏、仓位、体检、组合快照都是同一套影子行情的下游，只删仓位会让
     * {@code realizedPnl} / {@code pnlSummary} 继续带着上一批的已实现盈亏，复盘时历史与新区间混在一起，
     * 这正是「清空历史记录」要避免的。</p>
     *
     * <p>为什么 <b>不</b>删 {@code reason LIKE 'LIVE_ORDER%'} 的订单：那是真实下单的审计流水，不是影子行情，
     * 而且实盘日额度（{@link #realNotionalSince(long)}）就靠它统计；一并删掉就等于把当日已下单的名义清零，
     * 当天会超出真实单的日上限。</p>
     *
     * <p>单事务：要么整批清干净，要么一行不动，不留下「仓位没了但体检还是上一批」的半套状态。</p>
     */
    @Transactional
    public Map<String, Long> clearLedger() {
        Map<String, Long> removed = new java.util.LinkedHashMap<>();
        removed.put("cashLedger", (long) jdbcTemplate.update("DELETE FROM okx_shadow_cash_ledger"));
        removed.put("orders", (long) jdbcTemplate.update(
                "DELETE FROM okx_shadow_order WHERE reason IS NULL OR reason NOT LIKE 'LIVE_ORDER%'"));
        removed.put("positions", (long) jdbcTemplate.update("DELETE FROM okx_shadow_position"));
        removed.put("healthChecks", (long) jdbcTemplate.update("DELETE FROM okx_health_check"));
        removed.put("portfolioSnapshots", (long) jdbcTemplate.update("DELETE FROM okx_portfolio_snapshot"));
        int updated = jdbcTemplate.update("""
                UPDATE okx_shadow_account
                SET epoch = epoch + 1, initial_capital_usd = 1000, cash_usd = 1000, realized_pnl_usd = 0,
                    fees_usd = 0, funding_usd = 0, started_at = now(), updated_at = now()
                WHERE id = 1
                """);
        if (updated == 0) {
            jdbcTemplate.update("""
                    INSERT INTO okx_shadow_account (id, epoch, initial_capital_usd, cash_usd, realized_pnl_usd,
                        fees_usd, funding_usd, started_at, updated_at)
                    VALUES (1, 1, 1000, 1000, 0, 0, 0, now(), now())
                    """);
        }
        removed.put("realOrdersKept", realOrderCount());
        return removed;
    }

    // ---------------------------------------------------------------- 单账户账本 v2

    private static final RowMapper<ShadowAccountRow> ACCOUNT_MAPPER = (ResultSet rs, int rowNum) ->
            new ShadowAccountRow(
                    rs.getInt("id"),
                    rs.getLong("epoch"),
                    rs.getDouble("initial_capital_usd"),
                    rs.getDouble("cash_usd"),
                    rs.getDouble("realized_pnl_usd"),
                    rs.getDouble("fees_usd"),
                    rs.getDouble("funding_usd"),
                    rs.getObject("started_at", OffsetDateTime.class),
                    rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<ShadowCashLedgerRow> CASH_MAPPER = (ResultSet rs, int rowNum) ->
            new ShadowCashLedgerRow(
                    rs.getLong("id"),
                    rs.getLong("ts_ms"),
                    rs.getString("entry_type"),
                    rs.getDouble("amount_usd"),
                    rs.getDouble("balance_after_usd"),
                    rs.getObject("trade_id", Long.class),
                    rs.getObject("order_id", Long.class),
                    rs.getString("note"),
                    rs.getObject("created_at", OffsetDateTime.class));

    public ShadowAccountRow findAccount() {
        List<ShadowAccountRow> rows = jdbcTemplate.query(
                "SELECT * FROM okx_shadow_account WHERE id = 1", ACCOUNT_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 事务内锁定账户行，所有现金/保证金/已实现变动都经这一行串行化。 */
    public ShadowAccountRow lockAccount() {
        List<ShadowAccountRow> rows = jdbcTemplate.query(
                "SELECT * FROM okx_shadow_account WHERE id = 1 FOR UPDATE", ACCOUNT_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertAccount(double initialCapitalUsd, long tsMs) {
        jdbcTemplate.update("""
                INSERT INTO okx_shadow_account (id, epoch, initial_capital_usd, cash_usd, realized_pnl_usd,
                    fees_usd, funding_usd, started_at, updated_at)
                VALUES (1, 0, ?, ?, 0, 0, 0, now(), now())
                ON CONFLICT (id) DO NOTHING
                """, initialCapitalUsd, initialCapitalUsd);
    }

    public void updateAccount(double cashUsd, double realizedPnlUsd, double feesUsd, double fundingUsd) {
        jdbcTemplate.update("""
                UPDATE okx_shadow_account
                SET cash_usd = ?, realized_pnl_usd = ?, fees_usd = ?, funding_usd = ?, updated_at = now()
                WHERE id = 1
                """, cashUsd, realizedPnlUsd, feesUsd, fundingUsd);
    }

    public long insertCashLedger(long tsMs, String entryType, double amountUsd, double balanceAfterUsd,
            Long tradeId, Long orderId, String note) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO okx_shadow_cash_ledger (ts_ms, entry_type, amount_usd, balance_after_usd, trade_id,
                    order_id, note)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, tsMs, entryType, amountUsd, balanceAfterUsd, tradeId, orderId, note);
        if (id == null) {
            throw new IllegalStateException("insert okx_shadow_cash_ledger returned no id");
        }
        return id;
    }

    public List<ShadowCashLedgerRow> cashLedger(String entryType, Long tradeId, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM okx_shadow_cash_ledger WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (entryType != null && !entryType.isBlank()) {
            sql.append(" AND entry_type = ?");
            args.add(entryType.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (tradeId != null) {
            sql.append(" AND trade_id = ?");
            args.add(tradeId);
        }
        sql.append(" ORDER BY ts_ms DESC, id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbcTemplate.query(sql.toString(), CASH_MAPPER, args.toArray());
    }

    public long countCashLedger(String entryType, Long tradeId) {
        StringBuilder sql = new StringBuilder("SELECT count(*) FROM okx_shadow_cash_ledger WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (entryType != null && !entryType.isBlank()) {
            sql.append(" AND entry_type = ?");
            args.add(entryType.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (tradeId != null) {
            sql.append(" AND trade_id = ?");
            args.add(tradeId);
        }
        Long n = jdbcTemplate.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    public ShadowOrderRow findOrderByClientId(String clientOrderId) {
        if (clientOrderId == null || clientOrderId.isBlank()) return null;
        List<ShadowOrderRow> rows = jdbcTemplate.query(
                ORDER_COLUMNS + " WHERE client_order_id = ?", ORDER_MAPPER, clientOrderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 订单明细（服务端筛选 + 分页）；source 为空表示全部，executions 传 SHADOW_ONLY 排除真实审计。 */
    public List<ShadowOrderRow> orderHistory(String status, String instId, String source, String action,
            String keyword, int limit, int offset) {
        List<Object> args = new java.util.ArrayList<>();
        String where = orderWhere(status, instId, source, action, keyword, args);
        args.add(limit);
        args.add(offset);
        return jdbcTemplate.query(ORDER_COLUMNS + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                ORDER_MAPPER, args.toArray());
    }

    public long countOrderHistory(String status, String instId, String source, String action, String keyword) {
        List<Object> args = new java.util.ArrayList<>();
        String where = orderWhere(status, instId, source, action, keyword, args);
        Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_shadow_order" + where, Long.class,
                args.toArray());
        return n == null ? 0L : n;
    }

    private String orderWhere(String status, String instId, String source, String action, String keyword,
            List<Object> args) {
        StringBuilder w = new StringBuilder(" WHERE 1 = 1");
        if (status != null && !status.isBlank()) {
            w.append(" AND status = ?");
            args.add(status.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (instId != null && !instId.isBlank()) {
            w.append(" AND upper(inst_id) LIKE ?");
            args.add("%" + instId.trim().toUpperCase(java.util.Locale.ROOT) + "%");
        }
        if ("SHADOW_ONLY".equalsIgnoreCase(source)) {
            w.append(" AND COALESCE(source, 'SHADOW') <> 'LIVE_AUDIT'");
        } else if (source != null && !source.isBlank()) {
            w.append(" AND source = ?");
            args.add(source.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (action != null && !action.isBlank()) {
            w.append(" AND action = ?");
            args.add(action.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (keyword != null && !keyword.isBlank()) {
            w.append(" AND (upper(inst_id) LIKE ? OR upper(COALESCE(reason, '')) LIKE ? OR upper(COALESCE(action, '')) LIKE ?)");
            String k = "%" + keyword.trim().toUpperCase(java.util.Locale.ROOT) + "%";
            args.add(k);
            args.add(k);
            args.add(k);
        }
        return w.toString();
    }

    public List<ShadowPositionRow> positionHistory(String status, String instId, String side, String ownerKey,
            String keyword, int limit, int offset) {
        List<Object> args = new java.util.ArrayList<>();
        String where = positionWhere(status, instId, side, ownerKey, keyword, args);
        args.add(limit);
        args.add(offset);
        return jdbcTemplate.query(POSITION_COLUMNS + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                POSITION_MAPPER, args.toArray());
    }

    public long countPositionHistory(String status, String instId, String side, String ownerKey, String keyword) {
        List<Object> args = new java.util.ArrayList<>();
        String where = positionWhere(status, instId, side, ownerKey, keyword, args);
        Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_shadow_position" + where, Long.class,
                args.toArray());
        return n == null ? 0L : n;
    }

    public OffsetDateTime reentryBlockedUntil(String instId) {
        return jdbcTemplate.queryForObject("""
                SELECT max(reentry_blocked_until) FROM okx_shadow_position
                WHERE inst_id = ? AND status = 'CLOSED'
                """, OffsetDateTime.class, instId);
    }

    public int clearReentryBlocks(String instId) {
        if (instId == null || instId.isBlank()) {
            return jdbcTemplate.update("""
                    UPDATE okx_shadow_position SET reentry_blocked_until = NULL
                    WHERE reentry_blocked_until IS NOT NULL AND reentry_blocked_until > now()
                    """);
        }
        return jdbcTemplate.update("""
                UPDATE okx_shadow_position SET reentry_blocked_until = NULL
                WHERE inst_id = ? AND reentry_blocked_until IS NOT NULL AND reentry_blocked_until > now()
                """, instId);
    }

    /** 当前仍在冷却期内的合约（每个合约只返回最晚到期时间），用于页面展示恢复入口。 */
    public List<Map<String, Object>> activeReentryBlocks() {
        return jdbcTemplate.query("""
                SELECT inst_id, max(reentry_blocked_until) AS until_ts FROM okx_shadow_position
                WHERE reentry_blocked_until > now()
                GROUP BY inst_id ORDER BY inst_id
                """, (rs, rowNum) -> {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("instId", rs.getString("inst_id"));
            item.put("reentryBlockedUntil", rs.getObject("until_ts", OffsetDateTime.class));
            return item;
        });
    }

    private String positionWhere(String status, String instId, String side, String ownerKey, String keyword,
            List<Object> args) {
        StringBuilder w = new StringBuilder(" WHERE 1 = 1");
        if (status != null && !status.isBlank()) {
            w.append(" AND status = ?");
            args.add(status.trim().toUpperCase(java.util.Locale.ROOT));
        }
        if (instId != null && !instId.isBlank()) {
            w.append(" AND upper(inst_id) LIKE ?");
            args.add("%" + instId.trim().toUpperCase(java.util.Locale.ROOT) + "%");
        }
        if (side != null && !side.isBlank()) {
            w.append(" AND side = ?");
            args.add(side.trim().toLowerCase(java.util.Locale.ROOT));
        }
        if (ownerKey != null && !ownerKey.isBlank()) {
            w.append(" AND owner_key = ?");
            args.add(ownerKey.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            w.append(" AND (upper(inst_id) LIKE ? OR upper(COALESCE(close_reason, '')) LIKE ? OR COALESCE(owner_key, '') LIKE ?)");
            String k = "%" + keyword.trim().toUpperCase(java.util.Locale.ROOT) + "%";
            args.add(k);
            args.add(k);
            args.add("%" + keyword.trim() + "%");
        }
        return w.toString();
    }
}
