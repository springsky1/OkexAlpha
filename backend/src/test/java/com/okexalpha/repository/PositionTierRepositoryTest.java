package com.okexalpha.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.okexalpha.repository.PositionTierRepository.TierRow;

/**
 * 仓位档位仓储：区间命中 / 未命中 / 整族替换 / 刷新时间。
 *
 * <p>纯单元测试：JdbcTemplate mock（与 ShadowRepositoryTest 同一套写法），不连库、不启 Spring。
 * SQL 的区间语义（左闭右闭、max_sz 为空表示无上限）只能靠断言 SQL 文本守住，这里一并锁住。</p>
 */
class PositionTierRepositoryTest {

    private JdbcTemplate jdbc;
    private PositionTierRepository repository;

    /** 每次 queryForList 拿到的 (instFamily, 下界, 上界) 实参。 */
    private final List<Object[]> mmrArgs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        repository = new PositionTierRepository(jdbc);
    }

    private void answerMmrWith(List<Double> rows) {
        when(jdbc.queryForList(anyString(), eq(Double.class), any(), any(), any())).thenAnswer(invocation -> {
            mmrArgs.add(new Object[] {invocation.getArgument(2), invocation.getArgument(3),
                    invocation.getArgument(4)});
            return rows;
        });
    }

    @Test
    @DisplayName("findMmr：命中档位返回该档 mmr，边界用 BigDecimal 原值传参")
    void findMmrHitsTier() {
        answerMmrWith(List.of(0.005d));

        OptionalDouble mmr = repository.findMmr("BTC-USDT", 500d);

        assertThat(mmr).isPresent();
        assertThat(mmr.getAsDouble()).isEqualTo(0.005d);
        assertThat(mmrArgs).hasSize(1);
        assertThat(mmrArgs.get(0)[0]).isEqualTo("BTC-USDT");
        // 下界与上界都按合约张数传，且是 BigDecimal（numeric <= double 会走隐式转换，精度不安全）
        assertThat(mmrArgs.get(0)[1]).isEqualTo(BigDecimal.valueOf(500d));
        assertThat(mmrArgs.get(0)[2]).isEqualTo(BigDecimal.valueOf(500d));
    }

    @Test
    @DisplayName("findMmr：SQL 是左闭右闭区间，且把 max_sz 为空的档当成无上限")
    void findMmrSqlIsInclusiveOnBothEnds() {
        answerMmrWith(List.of(0.004d));

        repository.findMmr("BTC-USDT", 1000d);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture(), eq(Double.class), any(), any(), any());
        assertThat(sql.getValue()).contains("min_sz <=");
        // 边界上的张数必须命中本档，所以是 >= 而不是 >
        assertThat(sql.getValue()).contains("max_sz >=");
        assertThat(sql.getValue()).contains("max_sz IS NULL");
        assertThat(sql.getValue()).contains("LIMIT 1");
    }

    @Test
    @DisplayName("findMmr：表里没有命中档位返回 empty")
    void findMmrEmptyWhenNoTier() {
        answerMmrWith(List.of());

        assertThat(repository.findMmr("BTC-USDT", 8_000_000d)).isEmpty();
    }

    @Test
    @DisplayName("findMmr：档位存在但 mmr 为 NULL 时返回 empty")
    void findMmrEmptyWhenMmrNull() {
        List<Double> rows = new ArrayList<>();
        rows.add(null);
        answerMmrWith(rows);

        assertThat(repository.findMmr("BTC-USDT", 500d)).isEmpty();
    }

    @Test
    @DisplayName("findMmr：空 instFamily 直接返回 empty，不打库")
    void findMmrEmptyFamilySkipsQuery() {
        assertThat(repository.findMmr("  ", 500d)).isEmpty();
        verify(jdbc, never()).queryForList(anyString(), eq(Double.class), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("replaceFamily：先删该族，再按 (family, type, tier) 批量插")
    void replaceFamilyDeletesThenBatchInserts() {
        List<TierRow> rows = List.of(
                new TierRow(1, 0d, 1000d, 0.004d, 0.01d, 100d),
                new TierRow(2, 1000.01d, 5000d, 0.005d, 0.015d, 66.66d));

        repository.replaceFamily("BTC-USDT", "SWAP", rows);

        verify(jdbc).update("DELETE FROM okx_position_tier WHERE inst_family = ?", "BTC-USDT");
        ArgumentCaptor<List<Object[]>> batch = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(anyString(), batch.capture());
        List<Object[]> inserted = batch.getValue();
        assertThat(inserted).hasSize(2);

        assertThat(inserted.get(0)[0]).isEqualTo("BTC-USDT");
        assertThat(inserted.get(0)[1]).isEqualTo("SWAP");
        assertThat(inserted.get(0)[2]).isEqualTo(1);
        assertThat(inserted.get(0)[5]).isEqualTo(BigDecimal.valueOf(0.004d));

        assertThat(inserted.get(1)[2]).isEqualTo(2);
        assertThat(inserted.get(1)[3]).isEqualTo(BigDecimal.valueOf(1000.01d));
        assertThat(inserted.get(1)[4]).isEqualTo(BigDecimal.valueOf(5000d));
    }

    @Test
    @DisplayName("replaceFamily：空档位只删不插（不会批量插空数组）")
    void replaceFamilyWithEmptyRowsOnlyDeletes() {
        repository.replaceFamily("BTC-USDT", "SWAP", List.of());

        verify(jdbc).update("DELETE FROM okx_position_tier WHERE inst_family = ?", "BTC-USDT");
        verify(jdbc, never()).batchUpdate(anyString(), anyList());
    }

    @Test
    @DisplayName("findByFamily：按 tier_no 升序返回整族档位，numeric 映射回 Double")
    void findByFamilyMapsRowsInOrder() throws Exception {
        ResultSet tier1 = resultRow(1, "0", "1000", "0.004", "0.01", "100");
        ResultSet tier2 = resultRow(2, "1000.01", "5000", "0.005", "0.015", "66.66");
        when(jdbc.query(anyString(), any(RowMapper.class), eq("BTC-USDT"))).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            RowMapper<TierRow> mapper = invocation.getArgument(1);
            return List.of(mapper.mapRow(tier1, 0), mapper.mapRow(tier2, 1));
        });

        List<TierRow> rows = repository.findByFamily("BTC-USDT");

        assertThat(rows).containsExactly(
                new TierRow(1, 0d, 1000d, 0.004d, 0.01d, 100d),
                new TierRow(2, 1000.01d, 5000d, 0.005d, 0.015d, 66.66d));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(RowMapper.class), eq("BTC-USDT"));
        assertThat(sql.getValue()).contains("ORDER BY tier_no");
    }

    @Test
    @DisplayName("findByFamily：空族直接返回空列表，不打库")
    void findByFamilyEmptyFamilySkipsQuery() {
        assertThat(repository.findByFamily(" ")).isEmpty();
        assertThat(repository.findByFamily(null)).isEmpty();
        verify(jdbc, never()).query(anyString(), any(RowMapper.class), any());
    }

    @Test
    @DisplayName("findByFamily：numeric 为 NULL 的列映射成 null（不是 0）")
    void findByFamilyKeepsNullColumns() throws Exception {
        ResultSet lastTier = resultRow(93, "1080000.01", null, "0.465", "0.5", null);
        when(jdbc.query(anyString(), any(RowMapper.class), eq("DOGE-USDT"))).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            RowMapper<TierRow> mapper = invocation.getArgument(1);
            return List.of(mapper.mapRow(lastTier, 0));
        });

        assertThat(repository.findByFamily("DOGE-USDT"))
                .containsExactly(new TierRow(93, 1080000.01d, null, 0.465d, 0.5d, null));
    }

    /** 造一行 ResultSet：只有 findByFamily 会读的那 6 列。 */
    private static ResultSet resultRow(Integer tierNo, String minSz, String maxSz, String mmr, String imr,
            String maxLever) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getInt("tier_no")).thenReturn(tierNo);
        when(rs.getBigDecimal("min_sz")).thenReturn(minSz == null ? null : new BigDecimal(minSz));
        when(rs.getBigDecimal("max_sz")).thenReturn(maxSz == null ? null : new BigDecimal(maxSz));
        when(rs.getBigDecimal("mmr")).thenReturn(mmr == null ? null : new BigDecimal(mmr));
        when(rs.getBigDecimal("imr")).thenReturn(imr == null ? null : new BigDecimal(imr));
        when(rs.getBigDecimal("max_lever")).thenReturn(maxLever == null ? null : new BigDecimal(maxLever));
        return rs;
    }

    @Test
    @DisplayName("lastRefreshed：有数据返回时间，没数据返回 empty")
    void lastRefreshedMapsTimestamp() {
        Timestamp ts = Timestamp.valueOf(LocalDateTime.of(2026, 11, 19, 9, 25, 3));
        when(jdbc.queryForObject(anyString(), eq(Timestamp.class), eq("BTC-USDT"))).thenReturn(ts);

        Optional<LocalDateTime> refreshed = repository.lastRefreshed("BTC-USDT");

        assertThat(refreshed).contains(ts.toLocalDateTime());
    }

    @Test
    @DisplayName("lastRefreshed：max() 为 NULL 时返回 empty")
    void lastRefreshedEmptyWhenNull() {
        when(jdbc.queryForObject(anyString(), eq(Timestamp.class), eq("BTC-USDT"))).thenReturn(null);

        assertThat(repository.lastRefreshed("BTC-USDT")).isEmpty();
    }

    @Test
    @DisplayName("countFamilies / countRows / lastRefreshedAll：空表返回 0 与 empty")
    void countsOnEmptyTable() {
        when(jdbc.queryForObject("SELECT count(DISTINCT inst_family) FROM okx_position_tier", Integer.class))
                .thenReturn(0);
        when(jdbc.queryForObject("SELECT count(*) FROM okx_position_tier", Long.class)).thenReturn(0L);
        when(jdbc.queryForObject("SELECT max(refreshed_at) FROM okx_position_tier", Timestamp.class)).thenReturn(null);

        assertThat(repository.countFamilies()).isZero();
        assertThat(repository.countRows()).isZero();
        assertThat(repository.lastRefreshedAll()).isEmpty();
        verify(jdbc, times(1)).queryForObject("SELECT count(*) FROM okx_position_tier", Long.class);
    }
}
