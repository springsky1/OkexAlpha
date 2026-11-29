package com.okexalpha.repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.okexalpha.domain.CoinProfile;

/**
 * okx_coin_profile：按币画像的落库与读取。
 *
 * <p>写入策略是「每次刷新追加一版」而不是覆盖：健康度判定流水里记了 profile_version，
 * 事后复盘时必须能复原「当时依据的是哪一版阈值」。覆盖写会让历史告警变成无法解释的数字。</p>
 *
 * <p>版本号用 {@code max(profile_version)+1} 在单条 SQL 里算，避免先查后插的竞态
 * （同币并发刷新时两条记录会抢到同一个版本号，而主键是 (inst_id, profile_version)）。</p>
 */
@Repository
public class CoinProfileRepository {

    private static final String COLUMNS = """
            inst_id, profile_version, computed_at, window_start_ms, window_end_ms,
            sigma_1h_pct, sigma_pctl_30d, atr_pct_1m, jump_count_30d, up_down_asym, vol_regime,
            er_30m, er_4h, max_adverse_bounce_30d, range_duration_p50_ms,
            spread_bps_med, spread_bps_p99, turnover_usd_24h, liq_tier, depth_ratio,
            mark_vs_last_bps, mark_vs_candle_bps, exit_impact_bps,
            funding_pctl_50, funding_pctl_95, oi_change_24h_pct, ls_ratio_pctl,
            sample_days, threshold_source, insufficient,
            ct_val, lot_sz, min_sz, min_notional_usd, max_lever, quality, detail
            """;

    private static final String INSERT_SQL = """
            INSERT INTO okx_coin_profile (
                inst_id, profile_version, computed_at, window_start_ms, window_end_ms,
                sigma_1h_pct, sigma_pctl_30d, atr_pct_1m, jump_count_30d, up_down_asym, vol_regime,
                er_30m, er_4h, max_adverse_bounce_30d, range_duration_p50_ms,
                spread_bps_med, spread_bps_p99, turnover_usd_24h, liq_tier, depth_ratio,
                mark_vs_last_bps, mark_vs_candle_bps, exit_impact_bps,
                funding_pctl_50, funding_pctl_95, oi_change_24h_pct, ls_ratio_pctl,
                sample_days, threshold_source, insufficient,
                ct_val, lot_sz, min_sz, min_notional_usd, max_lever, quality, detail)
            SELECT ?, COALESCE((SELECT max(profile_version) FROM okx_coin_profile WHERE inst_id = ?), 0) + 1,
                   ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                   ?::jsonb
            RETURNING profile_version
            """;

    private static final RowMapper<CoinProfile> MAPPER = (ResultSet rs, int rowNum) -> new CoinProfile(
            rs.getString("inst_id"),
            rs.getInt("profile_version"),
            rs.getObject("computed_at", OffsetDateTime.class),
            rs.getObject("window_start_ms", Long.class),
            rs.getObject("window_end_ms", Long.class),
            doubleOrNull(rs, "sigma_1h_pct"),
            doubleOrNull(rs, "sigma_pctl_30d"),
            doubleOrNull(rs, "atr_pct_1m"),
            rs.getObject("jump_count_30d", Integer.class),
            doubleOrNull(rs, "up_down_asym"),
            rs.getString("vol_regime"),
            doubleOrNull(rs, "er_30m"),
            doubleOrNull(rs, "er_4h"),
            doubleOrNull(rs, "max_adverse_bounce_30d"),
            rs.getObject("range_duration_p50_ms", Long.class),
            doubleOrNull(rs, "spread_bps_med"),
            doubleOrNull(rs, "spread_bps_p99"),
            doubleOrNull(rs, "turnover_usd_24h"),
            rs.getString("liq_tier"),
            doubleOrNull(rs, "depth_ratio"),
            doubleOrNull(rs, "mark_vs_last_bps"),
            doubleOrNull(rs, "mark_vs_candle_bps"),
            doubleOrNull(rs, "exit_impact_bps"),
            doubleOrNull(rs, "funding_pctl_50"),
            doubleOrNull(rs, "funding_pctl_95"),
            doubleOrNull(rs, "oi_change_24h_pct"),
            doubleOrNull(rs, "ls_ratio_pctl"),
            rs.getObject("sample_days", Integer.class),
            rs.getString("threshold_source"),
            rs.getBoolean("insufficient"),
            decimalOrNull(rs, "ct_val"),
            decimalOrNull(rs, "lot_sz"),
            decimalOrNull(rs, "min_sz"),
            doubleOrNull(rs, "min_notional_usd"),
            doubleOrNull(rs, "max_lever"),
            rs.getString("quality"),
            rs.getString("detail"));

    private final JdbcTemplate jdbcTemplate;

    public CoinProfileRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 写入一版画像，返回实际落库的版本号（由数据库分配，避免并发抢号）。 */
    public int insert(CoinProfile p) {
        Integer version = jdbcTemplate.queryForObject(INSERT_SQL, Integer.class,
                p.instId(), p.instId(), p.computedAt() == null ? OffsetDateTime.now() : p.computedAt(),
                p.windowStartMs(), p.windowEndMs(),
                p.sigma1hPct(), p.sigmaPctl30d(), p.atrPct1m(), p.jumpCount30d(), p.upDownAsym(), p.volRegime(),
                p.er30m(), p.er4h(), p.maxAdverseBounce30d(), p.rangeDurationP50Ms(),
                p.spreadBpsMed(), p.spreadBpsP99(), p.turnoverUsd24h(), p.liqTier(), p.depthRatio(),
                p.markVsLastBps(), p.markVsCandleBps(), p.exitImpactBps(),
                p.fundingPctl50(), p.fundingPctl95(), p.oiChange24hPct(), p.lsRatioPctl(),
                p.sampleDays(), p.thresholdSource(), p.insufficient(),
                decimal(p.ctVal()), decimal(p.lotSz()), decimal(p.minSz()), p.minNotionalUsd(), p.maxLever(),
                p.quality(), p.detailJson() == null ? "{}" : p.detailJson());
        return version == null ? 0 : version;
    }

    /** 某币最新一版画像；没有时返回 empty（调用方据此判定「数据不可用」而不是「一切正常」）。 */
    public Optional<CoinProfile> latest(String instId) {
        if (instId == null || instId.isBlank()) {
            return Optional.empty();
        }
        List<CoinProfile> rows = jdbcTemplate.query("SELECT " + COLUMNS
                + " FROM okx_coin_profile WHERE inst_id = ? ORDER BY profile_version DESC LIMIT 1",
                MAPPER, instId.trim());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 一批币各自的最新一版画像（一轮体检一次性取齐，避免 N 次查询）。 */
    public Map<String, CoinProfile> latestAll(List<String> instIds) {
        Map<String, CoinProfile> out = new HashMap<>();
        if (instIds == null || instIds.isEmpty()) {
            return out;
        }
        List<String> ids = instIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        if (ids.isEmpty()) {
            return out;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        // DISTINCT ON 是 PostgreSQL 专有语法，正好用来「每币取最新一版」，避免 N 次查询。
        List<CoinProfile> rows = jdbcTemplate.query("""
                SELECT DISTINCT ON (inst_id) %s
                  FROM okx_coin_profile
                 WHERE inst_id IN (%s)
                 ORDER BY inst_id, profile_version DESC
                """.formatted(COLUMNS, placeholders), MAPPER, ids.toArray());
        for (CoinProfile p : rows) {
            out.put(p.instId(), p);
        }
        return out;
    }

    /** 某币的画像历史（新→旧），用于复盘阈值演变。 */
    public List<CoinProfile> history(String instId, int limit) {
        return jdbcTemplate.query("SELECT " + COLUMNS
                + " FROM okx_coin_profile WHERE inst_id = ? ORDER BY profile_version DESC LIMIT ?",
                MAPPER, instId, Math.max(1, Math.min(500, limit)));
    }

    /** 已画像的币数（每币算一个）。 */
    public long countInstIds() {
        Long n = jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT inst_id) FROM okx_coin_profile", Long.class);
        return n == null ? 0L : n;
    }

    /** 某币最近一次画像时刻；从未画像时返回 null。 */
    public OffsetDateTime latestComputedAt(String instId) {
        return jdbcTemplate.queryForObject(
                "SELECT max(computed_at) FROM okx_coin_profile WHERE inst_id = ?", OffsetDateTime.class, instId);
    }

    private static Double doubleOrNull(ResultSet rs, String column) throws java.sql.SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

    /** numeric 列取 BigDecimal 再转 double：直接 getDouble 在 numeric 上依赖驱动隐式转换。 */
    private static Double decimalOrNull(ResultSet rs, String column) throws java.sql.SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    private static BigDecimal decimal(Double value) {
        return value == null || !Double.isFinite(value) ? null : BigDecimal.valueOf(value);
    }
}
