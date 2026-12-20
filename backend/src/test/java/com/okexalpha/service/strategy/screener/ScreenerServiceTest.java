package com.okexalpha.service.strategy.screener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.Bar;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.InstrumentRow;
import com.okexalpha.domain.KlineType;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;
import com.okexalpha.repository.CoinProfileRepository;
import com.okexalpha.repository.InstrumentRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.repository.MinOrderRepository;
import com.okexalpha.repository.ScreenSnapshotRepository;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link ScreenerService} 的编排行为：四条批量取数 → 打分 → 落库 → 下发信号。
 *
 * <p>打分器用真实实现（{@link ScreenScorer} 是纯函数），只 mock 数据源与下游，
 * 这样能同时验证「池子怎么拼出来的」与「落库字段对不对」。</p>
 */
class ScreenerServiceTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY_MS = 24L * 3600_000L;
    private static final String GOOD = "BTC-USDT-SWAP";
    private static final String THIN = "DOGE-USDT-SWAP";

    private final ScreenSnapshotRepository snapshots = mock(ScreenSnapshotRepository.class);
    private final InstrumentRepository instruments = mock(InstrumentRepository.class);
    private final CoinProfileRepository profiles = mock(CoinProfileRepository.class);
    private final MinOrderRepository minOrders = mock(MinOrderRepository.class);
    private final KlineRepository klines = mock(KlineRepository.class);
    private final EntrySignalService entrySignals = mock(EntrySignalService.class);

    private final ObjectMapper mapper = new ObjectMapper();

    private ScreenerService service;

    @BeforeEach
    void setUp() {
        service = new ScreenerService(snapshots, instruments, profiles, minOrders, klines, new ScreenScorer(),
                entrySignals, properties(false), mapper, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        when(instruments.findLiveUsdtSwaps()).thenReturn(List.of(instrument(GOOD), instrument(THIN)));
        Map<String, MinOrderRow> tradable = new LinkedHashMap<>();
        tradable.put(GOOD, minOrder(GOOD));
        tradable.put(THIN, minOrder(THIN));
        when(minOrders.findAllTradable()).thenReturn(tradable);
        Map<String, CoinProfile> profileMap = new LinkedHashMap<>();
        profileMap.put(GOOD, profile(GOOD));
        profileMap.put(THIN, profile(THIN));
        when(profiles.latestAll(anyList())).thenReturn(profileMap);
        Map<String, KlineRepository.Coverage> coverage = new LinkedHashMap<>();
        coverage.put(GOOD, new KlineRepository.Coverage(NOW - 30 * DAY_MS, NOW, 720L));
        coverage.put(THIN, new KlineRepository.Coverage(NOW - 30 * DAY_MS, NOW, 40L));
        when(klines.coverageAll(eq(KlineType.CANDLE.name()), eq(Bar.H1.code()), anyLong(), anyLong()))
                .thenReturn(coverage);
        when(snapshots.insert(any(ScreenSnapshotRow.class))).thenReturn(42L);
        when(entrySignals.emit(anyLong(), anyList(), anyString(), any(), anyLong(), anyInt()))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("runOnce：批量取四份数据各一次，缺 K 线的币落 DATA_INSUFFICIENT")
    void runOnceScoresUniverse() {
        ScreenerService.RunResult result = service.runOnce("manual");

        assertThat(result.snapshot().universeSize()).isEqualTo(2);
        assertThat(result.snapshot().passedCount()).isEqualTo(1);
        assertThat(result.snapshot().rejectedCount()).isEqualTo(1);
        assertThat(result.rows()).extracting(ScreenRow::instId).containsExactly(GOOD, THIN);
        assertThat(result.rows().get(1).rejectCode()).isEqualTo(ScreenerDefaults.REJECT_DATA_INSUFFICIENT);
        verify(instruments).findLiveUsdtSwaps();
        verify(minOrders).findAllTradable();
        verify(profiles).latestAll(List.of(GOOD, THIN));
    }

    @Test
    @DisplayName("runOnce：快照落 weights/params JSON，明细按快照 id 批量写")
    void runOncePersistsSnapshotAndRows() {
        service.runOnce("manual");

        ArgumentCaptor<ScreenSnapshotRow> snapshot = ArgumentCaptor.forClass(ScreenSnapshotRow.class);
        verify(snapshots).insert(snapshot.capture());
        assertThat(snapshot.getValue().runId()).startsWith("SCR-" + NOW + "-");
        assertThat(snapshot.getValue().createdAtMs()).isEqualTo(NOW);
        assertThat(snapshot.getValue().weightsJson()).contains("sum").contains("turnover");
        assertThat(snapshot.getValue().paramsJson()).contains("topN").contains("entryRule")
                .contains("ALWAYS_IN");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ScreenRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(snapshots).insertRows(eq(42L), rows.capture());
        assertThat(rows.getValue()).hasSize(2);
    }

    @Test
    @DisplayName("runOnce：只把通过者按 rank 升序交给信号服务，并用配置的 topN/TTL/规则")
    void runOnceEmitsSignalsForPassedRows() {
        service.runOnce("manual");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ScreenRow>> passed = ArgumentCaptor.forClass(List.class);
        verify(entrySignals).emit(eq(42L), passed.capture(), eq(EntrySignalRow.SIDE_LONG),
                eq("ALWAYS_IN"), eq(900_000L), eq(10));
        assertThat(passed.getValue()).extracting(ScreenRow::instId).containsExactly(GOOD);
    }

    @Test
    @DisplayName("runOnce：池子为空时不查画像/覆盖率，仍落一张 0 通过的快照")
    void runOnceHandlesEmptyUniverse() {
        when(instruments.findLiveUsdtSwaps()).thenReturn(List.of());

        ScreenerService.RunResult result = service.runOnce("manual");

        assertThat(result.snapshot().universeSize()).isZero();
        assertThat(result.rows()).isEmpty();
        verify(profiles, never()).latestAll(anyList());
        verify(klines, never()).coverageAll(anyString(), anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("runOnce：enabled=false 也能手动跑（开关只管定时器）")
    void runOnceIgnoresEnabledFlag() {
        assertThat(properties(false).strategy().screener().enabled()).isFalse();
        assertThat(service.runOnce("manual").snapshot().universeSize()).isEqualTo(2);
    }

    @Test
    @DisplayName("scheduledRun：enabled=false 时直接返回，不落快照")
    void scheduledRunSkipsWhenDisabled() {
        service.scheduledRun();
        verify(snapshots, never()).insert(any(ScreenSnapshotRow.class));
    }

    @Test
    @DisplayName("scheduledRun：enabled=true 时真的跑一轮")
    void scheduledRunRunsWhenEnabled() {
        ScreenerService enabled = new ScreenerService(snapshots, instruments, profiles, minOrders, klines,
                new ScreenScorer(), entrySignals, properties(true), mapper,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        enabled.scheduledRun();
        verify(snapshots).insert(any(ScreenSnapshotRow.class));
    }

    @Test
    @DisplayName("runOnce：配置缺失时抛 IllegalStateException 而不是发一笔没参数的信号")
    void runOnceRequiresConfig() {
        ScreenerService bare = new ScreenerService(snapshots, instruments, profiles, minOrders, klines,
                new ScreenScorer(), entrySignals, noScreenerProperties(), mapper,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        assertThatThrownBy(() -> bare.runOnce("manual"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("screener");
    }

    @Test
    @DisplayName("latestSnapshot / rows 直接委托仓储")
    void queriesDelegate() {
        ScreenSnapshotRow row = new ScreenSnapshotRow(7L, "SCR-1", NOW, 3, 2, 1, "{}", "{}");
        when(snapshots.latest()).thenReturn(Optional.of(row));
        when(snapshots.rows(7L, true, 50)).thenReturn(List.of());

        assertThat(service.latestSnapshot()).contains(row);
        assertThat(service.rows(7L, true, 50)).isEmpty();
        verify(snapshots).rows(7L, true, 50);
    }

    // ---------- fixture ----------

    private static OkxProperties properties(boolean enabled) {
        OkxProperties d = OkxProperties.defaults();
        OkxProperties.Strategy st = d.strategy();
        OkxProperties.Strategy.Screener base = st.screener();
        OkxProperties.Strategy.Screener cfg = new OkxProperties.Strategy.Screener(enabled, base.intervalMs(),
                base.topN(), base.maxPositions(), base.capitalUsd(), base.entryRule(), base.ttlMs(),
                base.weights(), base.realEnabled(), base.realStrategyId(), base.realInitOrdAmtUsd(),
                base.realMaxOpenOrders(), base.realMaxOrdersPerRun(), base.realMaxOrdersPerDay());
        return new OkxProperties(d.baseUrl(), d.connectTimeoutMs(), d.readTimeoutMs(), d.userAgent(), d.retry(),
                d.rateLimit(), d.backfill(), d.sync(), d.schedule(), d.apiLog(), d.db(),
                new OkxProperties.Strategy(st.enabled(), st.shadow(), st.health(), st.backtest(), st.trading(),
                        cfg));
    }

    private static OkxProperties noScreenerProperties() {
        OkxProperties d = OkxProperties.defaults();
        OkxProperties.Strategy st = d.strategy();
        return new OkxProperties(d.baseUrl(), d.connectTimeoutMs(), d.readTimeoutMs(), d.userAgent(), d.retry(),
                d.rateLimit(), d.backfill(), d.sync(), d.schedule(), d.apiLog(), d.db(),
                new OkxProperties.Strategy(st.enabled(), st.shadow(), st.health(), st.backtest(), st.trading(),
                        null));
    }

    private static InstrumentRow instrument(String instId) {
        return new InstrumentRow(instId, "SWAP", instId.replace("-USDT-SWAP", "-USDT"), null,
                instId.substring(0, instId.indexOf('-')), "USDT", "USDT", "linear",
                null, null, null, BigDecimal.valueOf(20), null, null, null,
                NOW - 400 * DAY_MS, null, "live", null, null, null, null, null, "{}");
    }

    private static MinOrderRow minOrder(String instId) {
        return new MinOrderRow(instId, "SWAP", "USDT", 0.01d, "BTC", 1d, 0.1d, 0.01d, 0.1d, 50_000d,
                500d, 5d, 0.01d, true, null);
    }

    /** 一份各项都在通过线内的画像（liqTier=A、价差 3bp、深度 0.8、30 天窗口）。 */
    private static CoinProfile profile(String instId) {
        return new CoinProfile(instId, 1, OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW), ZoneOffset.UTC),
                NOW - 30 * DAY_MS, NOW,
                1.2d, 0.6d, 0.4d, 3, 1.0d, CoinProfile.VOL_NORMAL,
                0.4d, 0.5d, 2d, 3_600_000L,
                3d, 9d, 100_000_000d, CoinProfile.TIER_A, 0.8d,
                1.0d, 1.0d, 5d,
                0.0d, 0.01d, 0.02d, 0.5d,
                45, CoinProfile.SOURCE_SELF, false,
                0.01d, 0.1d, 0.1d, 10d, 25d, CoinProfile.QUALITY_GOOD, "{}");
    }
}
