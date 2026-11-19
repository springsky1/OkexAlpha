package com.okexalpha.repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * okx_position_tier：OKX 仓位档位（合约张数区间 → 维持保证金率 / 初始保证金率 / 最高杠杆）。
 *
 * <p>为什么需要它：穿仓赔付与爆仓价都取决于持仓所在档位的 MMR，而 MMR 随张数阶梯上升；
 * 拍脑袋用一个固定 MMR 会把大仓位的风险算小（BTC-USDT 第 1 档 0.4%、第 10 档 10%+，
 * DOGE-USDT 更是 93 档一路到 46.5%）。</p>
 *
 * <p>区间语义（2026-11-19 实测 /public/position-tiers）：左闭右闭，且相邻档之间留 0.01 张的缝
 * （下一档 minSz = 上一档 maxSz + 0.01），所以 1000 张必然落在第 1 档、1000.01 张落第 2 档。</p>
 */
@Repository
public class PositionTierRepository {

    /**
     * 一档档位。数值列用包装类型：上游偶尔给空串（baseMaxLoan / maxLever 在某些族为空），
     * 空值落库为 NULL 而不是 0，避免把「无上限」误读成「上限 0」。
     */
    public record TierRow(int tierNo, Double minSz, Double maxSz, Double mmr, Double imr, Double maxLever) {
    }

    private static final String MMR_SQL = """
            SELECT mmr FROM okx_position_tier
             WHERE inst_family = ?
               AND min_sz <= ?
               AND (max_sz >= ? OR max_sz IS NULL)
             ORDER BY tier_no
             LIMIT 1
            """;

    private static final String DELETE_FAMILY_SQL = "DELETE FROM okx_position_tier WHERE inst_family = ?";

    private static final String INSERT_SQL = """
            INSERT INTO okx_position_tier
                (inst_family, inst_type, tier_no, min_sz, max_sz, mmr, imr, max_lever, refreshed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, now())
            """;

    private static final RowMapper<TierRow> TIER_ROW_MAPPER = (rs, rowNum) -> new TierRow(
            rs.getInt("tier_no"),
            doubleOrNull(rs, "min_sz"),
            doubleOrNull(rs, "max_sz"),
            doubleOrNull(rs, "mmr"),
            doubleOrNull(rs, "imr"),
            doubleOrNull(rs, "max_lever"));

    private static final String FIND_FAMILY_SQL = """
            SELECT tier_no, min_sz, max_sz, mmr, imr, max_lever
              FROM okx_position_tier
             WHERE inst_family = ?
             ORDER BY tier_no
            """;

    private final JdbcTemplate jdbcTemplate;

    public PositionTierRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 整族替换：先删该 family 再批量插，单事务，避免刷新到一半留下半套档位（那会让 MMR 落到错的档）。
     * rows 为空时只删不插。
     */
    @Transactional
    public void replaceFamily(String instFamily, String instType, List<TierRow> rows) {
        jdbcTemplate.update(DELETE_FAMILY_SQL, instFamily);
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<>(rows.size());
        for (TierRow row : rows) {
            batch.add(new Object[] {
                    instFamily,
                    instType,
                    row.tierNo(),
                    decimal(row.minSz()),
                    decimal(row.maxSz()),
                    decimal(row.mmr()),
                    decimal(row.imr()),
                    decimal(row.maxLever())});
        }
        jdbcTemplate.batchUpdate(INSERT_SQL, batch);
    }

    /**
     * 查该族在给定张数下的 MMR。
     *
     * <p>张数用 BigDecimal 传参与 numeric 列比较：double 走隐式转换在边界（如 1000.01）不可靠。
     * 未命中或表里没有该族返回 {@link OptionalDouble#empty()}，由调用方决定默认值。</p>
     */
    public OptionalDouble findMmr(String instFamily, double contracts) {
        if (instFamily == null || instFamily.isBlank()) {
            return OptionalDouble.empty();
        }
        BigDecimal size = BigDecimal.valueOf(contracts);
        List<Double> rows = jdbcTemplate.queryForList(MMR_SQL, Double.class, instFamily.trim(), size, size);
        if (rows == null || rows.isEmpty() || rows.get(0) == null) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(rows.get(0));
    }

    /**
     * 该族全部档位，按 tier_no 升序（回测/风控侧自己算区间或做整表查表用）。
     *
     * <p>不在这里做区间过滤：调用方常常要遍历整套档位（如按档位算不同仓位的保证金阶梯），
     * 单点查询走 {@link #findMmr(String, double)} 更省。</p>
     */
    public List<TierRow> findByFamily(String instFamily) {
        if (instFamily == null || instFamily.isBlank()) {
            return List.of();
        }
        return jdbcTemplate.query(FIND_FAMILY_SQL, TIER_ROW_MAPPER, instFamily.trim());
    }

    /** 该 family 最近一次刷新时间（库里 refreshed_at 的最大值）。 */
    public Optional<LocalDateTime> lastRefreshed(String instFamily) {
        Timestamp ts = jdbcTemplate.queryForObject(
                "SELECT max(refreshed_at) FROM okx_position_tier WHERE inst_family = ?",
                Timestamp.class, instFamily);
        return ts == null ? Optional.empty() : Optional.of(ts.toLocalDateTime());
    }

    /** 全表最近一次刷新时间（GET /api/v1/sync/position-tiers 的头部用）。 */
    public Optional<LocalDateTime> lastRefreshedAll() {
        Timestamp ts = jdbcTemplate.queryForObject("SELECT max(refreshed_at) FROM okx_position_tier", Timestamp.class);
        return ts == null ? Optional.empty() : Optional.of(ts.toLocalDateTime());
    }

    /** 已有档位的品种族数量。 */
    public int countFamilies() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT inst_family) FROM okx_position_tier", Integer.class);
        return count == null ? 0 : count;
    }

    /** 档位总行数。 */
    public long countRows() {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM okx_position_tier", Long.class);
        return count == null ? 0L : count;
    }

    private static Double doubleOrNull(ResultSet rs, String column) throws SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.doubleValue();
    }

    private static BigDecimal decimal(Double value) {
        return value == null ? null : BigDecimal.valueOf(value);
    }
}
