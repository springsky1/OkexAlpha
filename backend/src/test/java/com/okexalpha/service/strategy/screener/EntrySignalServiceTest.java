package com.okexalpha.service.strategy.screener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.error.ConflictException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.error.UnprocessableException;
import com.okexalpha.repository.EntrySignalRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.TradingGate;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.service.strategy.shadow.ShadowQueryService;
import com.okexalpha.web.dto.ShadowOpenRequest;

/**
 * {@link EntrySignalService} 的行为：只发 ALWAYS_IN、按 topN 截断、同币去重、采纳前四项本地校验。
 */
class EntrySignalServiceTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final String INST = "BTC-USDT-SWAP";

    private final EntrySignalRepository signals = mock(EntrySignalRepository.class);
    private final ShadowQueryService query = mock(ShadowQueryService.class);
    private final ShadowRepository shadows = mock(ShadowRepository.class);
    private final ShadowEngine engine = mock(ShadowEngine.class);
    private final TradingGate gate = mock(TradingGate.class);

    private EntrySignalService service;

    @BeforeEach
    void setUp() {
        service = new EntrySignalService(signals, query, shadows, engine, gate, properties(10, 100d),
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        when(signals.recent(anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
        when(signals.insert(any(EntrySignalRow.class))).thenAnswer(inv -> {
            EntrySignalRow row = inv.getArgument(0);
            return row.id() == 0L ? 77L : row.id();
        });
        when(shadows.openPositions()).thenReturn(List.of());
        when(shadows.totalOpenMargin()).thenReturn(0d);
        when(gate.evaluate()).thenReturn(new GateReport("SHADOW", false, List.of("MODE=SHADOW"),
                List.of(), Map.of()));
        when(engine.lastPrice(INST)).thenReturn(50_000d);
    }

    // ---------- emit ----------

    @Test
    @DisplayName("emit：空 through 列表 / topN<=0 直接返回空，不碰数据库")
    void emitReturnsEmptyWhenNothingToDo() {
        assertThat(service.emit(1L, List.of(), "LONG", "ALWAYS_IN", 900_000L, 10)).isEmpty();
        assertThat(service.emit(1L, passed(), "LONG", "ALWAYS_IN", 900_000L, 0)).isEmpty();
        verify(signals, never()).insert(any(EntrySignalRow.class));
    }

    @Test
    @DisplayName("emit：非 ALWAYS_IN 规则不发信号（v1 只支持无条件下单）")
    void emitSkipsUnsupportedRule() {
        assertThat(service.emit(1L, passed(), "LONG", "BREAKOUT", 900_000L, 10)).isEmpty();
        verify(signals, never()).insert(any(EntrySignalRow.class));
    }

    @Test
    @DisplayName("emit：规则留空回落 ALWAYS_IN")
    void emitFallsBackToDefaultRule() {
        List<EntrySignalRow> out = service.emit(1L, passed(), "LONG", "  ", 900_000L, 10);
        assertThat(out).hasSize(2);
        assertThat(out.get(0).rule()).isEqualTo(EntrySignalService.DEFAULT_RULE);
    }

    @Test
    @DisplayName("emit：落选行即使混在列表里也不发信号")
    void emitSkipsRejectedRows() {
        List<EntrySignalRow> out = service.emit(1L, passed(), "LONG", "ALWAYS_IN", 900_000L, 10);
        assertThat(out).extracting(EntrySignalRow::instId)
                .containsExactly(INST, "ETH-USDT-SWAP");
    }

    @Test
    @DisplayName("emit：按 topN 截断，快照/价格/时钟都落到信号上")
    void emitCapsAtTopN() {
        List<EntrySignalRow> out = service.emit(9L, passed(), "LONG", "ALWAYS_IN", 900_000L, 1);
        assertThat(out).hasSize(1);
        EntrySignalRow row = out.get(0);
        assertThat(row.id()).isEqualTo(77L);
        assertThat(row.snapshotId()).isEqualTo(9L);
        assertThat(row.instId()).isEqualTo(INST);
        assertThat(row.status()).isEqualTo(EntrySignalRow.PENDING);
        assertThat(row.priceAtSignal()).isEqualTo(50_000d);
        assertThat(row.signalTsMs()).isEqualTo(NOW);
        assertThat(row.ttlMs()).isEqualTo(900_000L);
    }

    @Test
    @DisplayName("emit：已有同币 PENDING 信号时跳过，只发新的那个")
    void emitSkipsAlreadyPending() {
        when(signals.recent(eq(EntrySignalRow.PENDING), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(pending(INST)));
        List<EntrySignalRow> out = service.emit(1L, passed(), "LONG", "ALWAYS_IN", 900_000L, 10);
        assertThat(out).hasSize(1);
        assertThat(out.get(0).instId()).isEqualTo("ETH-USDT-SWAP");
    }

    // ---------- take ----------

    @Test
    @DisplayName("take：非 PENDING 信号不能重复采纳")
    void takeRejectsNonPending() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.TAKEN, INST)));
        assertThatThrownBy(() -> service.take(5L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("TAKEN");
    }

    @Test
    @DisplayName("take：信号不存在抛 404")
    void takeRejectsMissingSignal() {
        when(signals.findById(404L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.take(404L)).isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("take：同一 instId 已有持仓时拒绝")
    void takeRejectsDuplicateInst() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.openPositions()).thenReturn(List.of(position(INST)));
        assertThatThrownBy(() -> service.take(5L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("已经有");
        verify(query, never()).open(any(ShadowOpenRequest.class));
    }

    @Test
    @DisplayName("take：名额已满时拒绝")
    void takeRejectsWhenSlotsFull() {
        EntrySignalService full = new EntrySignalService(signals, query, shadows, engine, gate,
                properties(1, 100d), Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.openPositions()).thenReturn(List.of(position("SOL-USDT-SWAP")));
        assertThatThrownBy(() -> full.take(5L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("名额已满");
    }

    @Test
    @DisplayName("take：没有最小开仓快照时抛 422")
    void takeRejectsWithoutMinOrder() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.findMinOrder(INST)).thenReturn(null);
        assertThatThrownBy(() -> service.take(5L))
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("最小开仓");
    }

    @Test
    @DisplayName("take：预算不足时抛 422")
    void takeRejectsOverBudget() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.findMinOrder(INST)).thenReturn(minOrder());
        when(shadows.totalOpenMargin()).thenReturn(99.5d);
        assertThatThrownBy(() -> service.take(5L))
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("预算不足");
    }

    @Test
    @DisplayName("take：成功后开影子单、置 TAKEN、返回仓位与门禁快照")
    void takeOpensShadowPosition() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.findMinOrder(INST)).thenReturn(minOrder());
        when(signals.markTaken(5L, 321L)).thenReturn(1);
        when(query.open(any(ShadowOpenRequest.class))).thenReturn(opened(321L));

        EntrySignalService.TakeResult result = service.take(5L);

        assertThat(result.position()).containsEntry("id", 321L);
        assertThat(result.gate()).containsEntry("mode", "SHADOW")
                .containsEntry("liveAllowed", false);
        assertThat(result.signal().id()).isEqualTo(5L);
        verify(signals).markTaken(5L, 321L);
    }

    @Test
    @DisplayName("take：采纳时 sz 传 null 且沿用信号价，让引擎只开 minSz 张")
    void takeOpensWithSignalPriceAndNullSize() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.findMinOrder(INST)).thenReturn(minOrder());
        when(signals.markTaken(5L, 321L)).thenReturn(1);
        when(query.open(any(ShadowOpenRequest.class))).thenReturn(opened(321L));

        service.take(5L);

        org.mockito.ArgumentCaptor<ShadowOpenRequest> captor =
                org.mockito.ArgumentCaptor.forClass(ShadowOpenRequest.class);
        verify(query).open(captor.capture());
        assertThat(captor.getValue().instId()).isEqualTo(INST);
        assertThat(captor.getValue().side()).isEqualTo("long");
        assertThat(captor.getValue().sz()).isNull();
        assertThat(captor.getValue().px()).isEqualTo(12.5d);
    }

    @Test
    @DisplayName("take：并发丢了（markTaken=0）时平掉刚开的仓位并抛冲突")
    void takeRollsBackWhenLosingRace() {
        when(signals.findById(5L)).thenReturn(Optional.of(signal(5L, EntrySignalRow.PENDING, INST)));
        when(shadows.findMinOrder(INST)).thenReturn(minOrder());
        when(signals.markTaken(5L, 321L)).thenReturn(0);
        when(query.open(any(ShadowOpenRequest.class))).thenReturn(opened(321L));

        assertThatThrownBy(() -> service.take(5L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("并发");
        verify(query).closePosition(321L);
    }

    // ---------- 读 ----------

    @Test
    @DisplayName("recent：先冲过期再取列表")
    void recentExpiresFirst() {
        when(signals.recent(eq(EntrySignalRow.PENDING), eq(10))).thenReturn(List.of(pending(INST)));
        assertThat(service.recent(EntrySignalRow.PENDING, 10)).hasSize(1);
        verify(signals).expireOverdue(NOW);
    }

    // ---------- fixture ----------

    private static OkxProperties properties(int maxPositions, double capitalUsd) {
        OkxProperties d = OkxProperties.defaults();
        OkxProperties.Strategy st = d.strategy();
        OkxProperties.Strategy.Screener base = st.screener();
        OkxProperties.Strategy.Screener cfg = new OkxProperties.Strategy.Screener(base.enabled(),
                base.intervalMs(), base.topN(), maxPositions, capitalUsd, base.entryRule(), base.ttlMs(),
                base.weights(), base.realEnabled(), base.realStrategyId(), base.realInitOrdAmtUsd(),
                base.realMaxOpenOrders(), base.realMaxOrdersPerRun(), base.realMaxOrdersPerDay());
        return new OkxProperties(d.baseUrl(), d.connectTimeoutMs(), d.readTimeoutMs(), d.userAgent(), d.retry(),
                d.rateLimit(), d.backfill(), d.sync(), d.schedule(), d.apiLog(), d.db(),
                new OkxProperties.Strategy(st.enabled(), st.shadow(), st.health(), st.backtest(), st.trading(),
                        cfg));
    }

    private static List<ScreenRow> passed() {
        List<ScreenRow> rows = new ArrayList<>();
        rows.add(new ScreenRow(0L, 0L, INST, 88d, 1, true, null, "{}"));
        rows.add(new ScreenRow(0L, 0L, "ETH-USDT-SWAP", 77d, 2, true, null, "{}"));
        rows.add(new ScreenRow(0L, 0L, "DOGE-USDT-SWAP", null, null, false, "TOO_ILLIQUID", "{}"));
        return rows;
    }

    private static EntrySignalRow signal(long id, String status, String instId) {
        return new EntrySignalRow(id, 1L, instId, EntrySignalRow.SIDE_LONG, EntrySignalService.DEFAULT_RULE,
                88d, 1, 12.5d, NOW, 900_000L, status, null, null);
    }

    private static EntrySignalRow pending(String instId) {
        return signal(1L, EntrySignalRow.PENDING, instId);
    }

    private static ShadowPositionRow position(String instId) {
        return new ShadowPositionRow(9L, null, instId, "long", 1d, 100d, 100d, 100d, 0d, 5d, null, 20d,
                "OPEN", null, null, null);
    }

    private static MinOrderRow minOrder() {
        return new MinOrderRow(INST, "SWAP", "USDT", 0.01d, "BTC", 1d, 0.1d, 0.01d, 0.1d, 50_000d, 500d,
                5d, 0.01d, true, null);
    }

    private static Map<String, Object> opened(long positionId) {
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("id", positionId);
        position.put("instId", INST);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("position", position);
        return out;
    }
}
