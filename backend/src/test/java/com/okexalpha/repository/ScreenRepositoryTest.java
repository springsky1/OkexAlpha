package com.okexalpha.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;

/**
 * 筛选三张表的 SQL 契约。
 *
 * <p>这一层只保证「写进去的是这些列、读出来的是这些列、状态机只走允许的转移」；
 * 分数怎么算、名额怎么扣全在 service 层，别在仓库里藏业务。</p>
 */
class ScreenRepositoryTest {

    private JdbcTemplate jdbc;
    private ScreenSnapshotRepository snapshots;
    private EntrySignalRepository signals;

    private final List<String> sqls = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        snapshots = new ScreenSnapshotRepository(jdbc);
        signals = new EntrySignalRepository(jdbc);
    }

    /** 每个 stub 都把真实 SQL 记进 sqls：断言的是「拼出来的语句」，不是「方法被调过」。 */
    private void stubLong(long value) {
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return value;
        });
    }

    private void stubRows(List<?> rows) {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return rows;
        });
    }

    private void stubRowsNoArgs(List<?> rows) {
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return rows;
        });
    }

    private void stubUpdate(int changed) {
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return changed;
        });
    }

    private ScreenSnapshotRow snapshot() {
        return new ScreenSnapshotRow(0L, "run-1", 1_700_000_000_000L, 200, 10, 190,
                "{\"turnover\":0.35}", "{\"minListDays\":180}");
    }

    @Test
    @DisplayName("快照写入用 RETURNING id，权重与参数按 jsonb 绑定")
    void insertsSnapshotWithJsonbCasts() {
        stubLong(42L);

        long id = snapshots.insert(snapshot());

        assertThat(id).isEqualTo(42L);
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("insert into okx_screen_snapshot");
        assertThat(sql).contains("returning id");
        // jsonb 列必须显式转，否则驱动会把 String 当成 text 报类型不符
        assertThat(sql).contains("?::jsonb");
    }

    @Test
    @DisplayName("空的行列表不发起批量写入")
    void skipsEmptyRows() {
        snapshots.insertRows(7L, List.of());

        verify(jdbc, never()).batchUpdate(anyString(), ArgumentMatchers.<List<Object[]>>any());
    }

    @Test
    @DisplayName("行批量写入按 (snapshot_id, inst_id) 幂等：重复写同一轮不炸")
    void batchInsertRowsIsIdempotent() {
        when(jdbc.batchUpdate(anyString(), ArgumentMatchers.<List<Object[]>>any())).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return new int[] { 1, 1 };
        });

        int[] out = snapshots.insertRows(7L, List.of(
                new ScreenRow(0L, 7L, "BTC-USDT-SWAP", 88.0d, 1, true, null, "{}"),
                new ScreenRow(0L, 7L, "DOGE-USDT-SWAP", null, null, false, "TOO_YOUNG", "{}")));

        assertThat(out).hasSize(2);
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("on conflict (snapshot_id, inst_id) do nothing");
    }

    @Test
    @DisplayName("latest 取 created_at_ms 最大的一轮")
    void latestOrdersByCreatedAt() {
        stubRowsNoArgs(List.of(snapshot()));

        Optional<ScreenSnapshotRow> got = snapshots.latest();

        assertThat(got).isPresent();
        assertThat(got.get().runId()).isEqualTo("run-1");
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("order by created_at_ms desc");
        assertThat(sql).contains("limit 1");
    }

    @Test
    @DisplayName("通过者按 rank 升序；看落选者时不加 passed 过滤")
    void rowsFilterSwitch() {
        stubRows(List.of());

        snapshots.rows(7L, true, 20);
        snapshots.rows(7L, false, 20);

        assertThat(sqls.get(0).toLowerCase()).contains("passed = true");
        assertThat(sqls.get(0).toLowerCase()).contains("order by rank asc nulls last");
        assertThat(sqls.get(1).toLowerCase()).doesNotContain("passed = true");
    }

    @Test
    @DisplayName("信号写入默认 PENDING，价格与分数可空")
    void insertsSignal() {
        stubLong(9L);

        long id = signals.insert(new EntrySignalRow(0L, 7L, "BTC-USDT-SWAP", EntrySignalRow.SIDE_LONG, "ALWAYS_IN",
                88.0d, 1, 42_000d, 1_700_000_000_000L, 900_000L, EntrySignalRow.PENDING, null, null));

        assertThat(id).isEqualTo(9L);
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("insert into okx_entry_signal");
        assertThat(sql).contains("returning id");
    }

    @Test
    @DisplayName("采纳只对 PENDING 生效：返回 0 表示抢输了，不能当成功")
    void markTakenOnlyFromPending() {
        stubUpdate(0);

        int changed = signals.markTaken(9L, 1234L);

        assertThat(changed).isZero();
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("status = 'taken'");
        assertThat(sql).contains("where id = ? and status = 'pending'");
    }

    @Test
    @DisplayName("过期只扫 PENDING 且已超 TTL 的信号")
    void expiresOverduePending() {
        stubUpdate(3);

        int changed = signals.expireOverdue(1_700_000_000_000L);

        assertThat(changed).isEqualTo(3);
        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("status = 'expired'");
        assertThat(sql).contains("signal_ts_ms + ttl_ms <=");
        assertThat(sql).contains("status = 'pending'");
    }

    @Test
    @DisplayName("按状态取最近信号，倒序")
    void listsRecentSignals() {
        stubRows(List.of());

        signals.recent(EntrySignalRow.PENDING, 20);

        String sql = sqls.get(0).toLowerCase();
        assertThat(sql).contains("order by signal_ts_ms desc");
        assertThat(sql).contains("where status = ?");
    }
}