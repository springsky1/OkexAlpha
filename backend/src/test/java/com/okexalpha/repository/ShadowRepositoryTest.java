package com.okexalpha.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 行情新鲜度探针：okx_kline 是 3 亿行级的 hypertable，按 bar 全表 max() 一次要 33 秒，
 * 而健康检查每 60 秒问一次。这两条断言守住修复的两个要点：
 * ① SQL 必须带 ts_ms 下界（TimescaleDB 才能按 chunk 排除，只扫最近 7 天）；
 * ② 结果要缓存，健康检查与实盘门禁在同一窗口只能各查一次库。
 */
class ShadowRepositoryTest {

    private JdbcTemplate jdbc;
    private ShadowRepository repository;

    private final List<String> sqls = new ArrayList<>();
    private final List<Object[]> argSets = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        repository = new ShadowRepository(jdbc);
    }

    private void answerWith(Long tsMs) {
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any())).thenAnswer(invocation -> {
            sqls.add(invocation.getArgument(0));
            argSets.add(new Object[] {invocation.getArgument(2), invocation.getArgument(3)});
            return tsMs;
        });
    }

    @Test
    @DisplayName("latestKlineTs：查询带 ts_ms 下界，且 7 天窗口内只查一次库")
    void latestKlineTsBoundsScanByChunkAndCaches() {
        long before = System.currentTimeMillis();
        answerWith(1_700_000_000_000L);

        Long first = repository.latestKlineTs("1m");
        Long second = repository.latestKlineTs("1m");

        assertThat(first).isEqualTo(1_700_000_000_000L);
        assertThat(second).isEqualTo(first);
        verify(jdbc, times(1)).queryForObject(anyString(), eq(Long.class), any(), any());

        assertThat(sqls).hasSize(1);
        assertThat(sqls.get(0)).contains("ts_ms >=");
        long lowerBound = (Long) argSets.get(0)[1];
        long now = System.currentTimeMillis();
        long sevenDaysAgo = before - 7L * 24 * 3600_000L - 60_000L;
        assertThat(lowerBound).isGreaterThanOrEqualTo(sevenDaysAgo).isLessThanOrEqualTo(now);
    }

    @Test
    @DisplayName("latestKlineTs：窗口内没有 K 线时返回 null，缓存也缓存这个 null")
    void latestKlineTsCachesNull() {
        answerWith(null);

        Long first = repository.latestKlineTs("1m");
        Long second = repository.latestKlineTs("1m");

        assertThat(first).isNull();
        assertThat(second).isNull();
        verify(jdbc, times(1)).queryForObject(anyString(), eq(Long.class), any(), any());
    }

    @Test
    @DisplayName("pnlSummary：CLOSED 行算已实现、OPEN 行算浮动，total 为两者之和")
    void pnlSummarySplitsRealizedFromUnrealized() throws Exception {
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ShadowRepository.PnlSummary>>any()))
                .thenAnswer(invocation -> {
                    sqls.add(invocation.getArgument(0));
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getDouble("realized")).thenReturn(-10663.27d);
                    when(rs.getDouble("unrealized")).thenReturn(-34.46d);
                    when(rs.getInt("closed_cnt")).thenReturn(400);
                    return mapper.mapRow(rs, 0);
                });

        ShadowRepository.PnlSummary pnl = repository.pnlSummary();

        assertThat(pnl.realizedPnlUsd()).isEqualTo(-10663.27d);
        assertThat(pnl.unrealizedPnlUsd()).isEqualTo(-34.46d);
        assertThat(pnl.totalPnlUsd()).isCloseTo(-10697.73d, org.assertj.core.api.Assertions.within(1e-9));
        assertThat(pnl.closedPositions()).isEqualTo(400);
        assertThat(sqls).hasSize(1);
        assertThat(sqls.get(0)).contains("FILTER (WHERE status = 'CLOSED')");
        assertThat(sqls.get(0)).contains("FILTER (WHERE status = 'OPEN')");
        assertThat(sqls.get(0)).doesNotContain("strategy_id");
    }

    @Test
    @DisplayName("latestKlineTs：不同 bar 各自缓存，互不串味")
    void latestKlineTsCachesPerBar() {
        answerWith(1_700_000_000_000L);

        repository.latestKlineTs("1m");
        repository.latestKlineTs("1H");

        verify(jdbc, times(2)).queryForObject(anyString(), eq(Long.class), any(), any());
    }

    @Test
    @DisplayName("clearLedger：只删影子行情行，LIVE_ORDER 真实下单流水保留")
    void clearLedgerKeepsRealOrderAudit() {
        when(jdbc.update(anyString())).thenAnswer(invocation -> {
            sqls.add(invocation.getArgument(0));
            return 3;
        });
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(7L);

        java.util.Map<String, Long> removed = repository.clearLedger();

        assertThat(sqls).hasSize(6);
        assertThat(sqls.get(0)).contains("DELETE FROM okx_shadow_cash_ledger");
        assertThat(sqls.get(1))
                .contains("DELETE FROM okx_shadow_order")
                .contains("NOT LIKE 'LIVE_ORDER%'");
        assertThat(sqls.get(2)).contains("DELETE FROM okx_shadow_position");
        assertThat(sqls.get(3)).contains("DELETE FROM okx_health_check");
        assertThat(sqls.get(4)).contains("DELETE FROM okx_portfolio_snapshot");
        assertThat(sqls.get(5)).contains("UPDATE okx_shadow_account");
        // 真实下单流水是日额度（realNotionalSince）与审计的唯一来源，清账本不能顺手删掉
        assertThat(sqls).noneMatch(sql -> sql.contains("okx_shadow_order WHERE reason LIKE 'LIVE_ORDER%' AND 1=1"));
        assertThat(removed).containsEntry("realOrdersKept", 7L).containsEntry("positions", 3L);
    }

    @Test
    @DisplayName("ledgerCounts：六个口径都来自独立的 count 查询，不混算")
    void ledgerCountsReadsEachBucket() {
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenAnswer(invocation -> {
            sqls.add(invocation.getArgument(0));
            return 5L;
        });

        ShadowRepository.LedgerCounts counts = repository.ledgerCounts();

        assertThat(sqls).hasSize(6);
        assertThat(sqls.get(0)).contains("FROM okx_shadow_position").doesNotContain("status");
        assertThat(sqls.get(1)).contains("FROM okx_shadow_position").contains("status = 'OPEN'");
        assertThat(sqls.get(2)).contains("FROM okx_shadow_order").doesNotContain("LIVE_ORDER");
        assertThat(sqls.get(3)).contains("FROM okx_shadow_order").contains("LIVE_ORDER");
        assertThat(sqls.get(4)).contains("FROM okx_health_check");
        assertThat(sqls.get(5)).contains("FROM okx_portfolio_snapshot");
        assertThat(counts.positions()).isEqualTo(5L);
        assertThat(counts.realOrders()).isEqualTo(5L);
    }
}
