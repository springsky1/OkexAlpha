package com.okexalpha.service.strategy.screener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRealBotRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.ConflictException;
import com.okexalpha.repository.EntrySignalRepository;
import com.okexalpha.repository.RuntimeSettingRepository;
import com.okexalpha.repository.ScreenRealBotRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.health.DcaBotService;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.TradingGate;

import tools.jackson.databind.ObjectMapper;

/**
 * {@link ScreenerRealOrderService} 的安全边界：开关、门禁、去重、额度、审计、批量上限。
 */
class ScreenerRealOrderServiceTest {

    private static final String INST = "SOL-USDT-SWAP";
    private static final long SIGNAL_ID = 11L;
    private static final long STRATEGY_ID = 7L;
    private static final long NOW = 1_700_000_000_000L;

    private EntrySignalRepository signals;
    private ScreenRealBotRepository realBots;
    private ShadowRepository shadow;
    private StrategyRepository strategies;
    private MartingaleBotService botService;
    private DcaBotService dcaBotService;
    private TradingGate gate;
    private OkxTradeClient tradeClient;

    @BeforeEach
    void setUp() {
        signals = mock(EntrySignalRepository.class);
        realBots = mock(ScreenRealBotRepository.class);
        shadow = mock(ShadowRepository.class);
        strategies = mock(StrategyRepository.class);
        botService = mock(MartingaleBotService.class);
        dcaBotService = mock(DcaBotService.class);
        gate = mock(TradingGate.class);
        tradeClient = mock(OkxTradeClient.class);

        when(strategies.find(STRATEGY_ID)).thenReturn(Optional.of(new StrategyRepository.StrategyRow(
                STRATEGY_ID, "real-martin", "PROMOTED", "REAL", "{}", "[]", null, null, null, null, null)));
        when(gate.evaluate()).thenReturn(allowed());
        when(gate.evaluate(any(TradingGate.OrderIntent.class))).thenReturn(allowed());
        when(botService.ongoing(anyString())).thenReturn(Collections.emptyList());
        when(tradeClient.positions("SWAP")).thenReturn(Collections.emptyList());
        when(realBots.findActiveBySignalId(anyLong())).thenReturn(Optional.empty());
        when(realBots.findActiveByInst(anyString())).thenReturn(Optional.empty());
        when(realBots.latestBySignalIds(anyList())).thenReturn(Map.of());
        when(botService.preview(anyString(), eq(STRATEGY_ID), any())).thenReturn(preview("LONG", 8d));
        when(signals.findById(SIGNAL_ID)).thenReturn(Optional.of(signal(SIGNAL_ID, INST, "LONG")));
    }

    @Test
    @DisplayName("status 汇总开关、门禁与 blocked 原因")
    void statusReportsDisabledAndBlockers() {
        GateReport blocked = new GateReport("SHADOW", false,
                List.of("交易总开关未打开", "MODE=SHADOW 不是真实模式"), List.of(), Map.of());
        when(gate.evaluate()).thenReturn(blocked);

        Map<String, Object> status = service(false, 100d).status();

        assertThat(status.get("realEnabled")).isEqualTo(false);
        assertThat(status.get("liveAllowed")).isEqualTo(false);
        assertThat(status.get("ready")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<String> blockers = (List<String>) status.get("blockers");
        assertThat(blockers).containsExactly("交易总开关未打开", "MODE=SHADOW 不是真实模式");
        assertThat(status.get("note")).asString().contains("未启用");
    }

    @Test
    @DisplayName("real-enabled=false 时 take 拒绝且绝不调用交易所")
    void takeRejectedWhenDisabled() {
        assertThatThrownBy(() -> service(false, 100d).take(SIGNAL_ID, null))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("real-enabled=false");
        verify(dcaBotService, never()).create(anyString(), any(), any());
        verify(realBots, never()).insertClaim(anyLong(), any(), anyString(), anyString(), anyLong());
    }

    @Test
    @DisplayName("同合约已有真实马丁机器人时拒绝重复开单")
    void takeRejectedWhenInstAlreadyHasBot() {
        when(realBots.findActiveByInst(INST)).thenReturn(Optional.of(realBot(1L, SIGNAL_ID, ScreenRealBotRow.CREATED, "algo-old")));

        assertThatThrownBy(() -> service(true, 100d).take(SIGNAL_ID, null))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("该合约已有真实马丁机器人");
        verify(dcaBotService, never()).create(anyString(), any(), any());
    }

    @Test
    @DisplayName("take 成功：先占位、再创建、置 TAKEN 并写 LIVE_ORDER 审计")
    void takeCreatesBotAndAudits() {
        when(realBots.insertClaim(eq(SIGNAL_ID), any(), eq(INST), eq("LONG"), anyLong())).thenReturn(42L);
        when(signals.markTakenReal(SIGNAL_ID)).thenReturn(1);
        when(dcaBotService.create(eq(INST), eq(STRATEGY_ID), any())).thenReturn(Map.of(
                "algoId", "algo-1", "investmentUsd", 1.6d, "notionalUsd", 8d));

        Map<String, Object> result = service(true, 100d).take(SIGNAL_ID, null);

        assertThat(result.get("algoId")).isEqualTo("algo-1");
        verify(realBots).insertClaim(eq(SIGNAL_ID), any(), eq(INST), eq("LONG"), anyLong());
        verify(realBots).markCreated(eq(42L), eq("algo-1"), eq(STRATEGY_ID), anyDouble(), anyDouble(),
                eq(1.6d), eq(8d), any(), any(), any(), anyLong());
        verify(signals).markTakenReal(SIGNAL_ID);
        verify(shadow).insertOrder(eq(STRATEGY_ID), eq(INST), eq("buy"), eq("market"), anyDouble(),
                anyDouble(), eq(8d), eq("FILLED"), eq(ScreenerRealOrderService.AUDIT_REASON), anyLong());
    }

    @Test
    @DisplayName("批量开单遵守单批上限，超出的跳过")
    void batchRespectsRunLimit() {
        EntrySignalRow first = signal(11L, INST, "LONG");
        EntrySignalRow second = signal(12L, "ETH-USDT-SWAP", "LONG");
        when(signals.findPendingBySnapshot(9L, 20)).thenReturn(List.of(first, second));
        when(realBots.insertClaim(eq(11L), any(), eq(INST), eq("LONG"), anyLong())).thenReturn(1L);
        when(signals.markTakenReal(11L)).thenReturn(1);
        when(dcaBotService.create(eq(INST), eq(STRATEGY_ID), any())).thenReturn(Map.of("algoId", "algo-1"));

        Map<String, Object> result = service(true, 100d).batch(9L, 1, null);

        assertThat(result.get("createdCount")).isEqualTo(1);
        assertThat((List<?>) result.get("skipped")).hasSize(1);
        verify(dcaBotService, never()).create(eq("ETH-USDT-SWAP"), any(), any());
    }

    @Test
    @DisplayName("当日真实名义额度不足时预览给出拒绝原因")
    void previewRejectsWhenDailyCapExceeded() {
        when(shadow.realNotionalSince(anyLong())).thenReturn(4.5d);

        Map<String, Object> result = service(true, 5d).previewOne(SIGNAL_ID, null);

        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) result.get("item");
        assertThat(item.get("eligible")).isEqualTo(false);
        assertThat((List<?>) item.get("reasons")).anySatisfy(reason -> assertThat(String.valueOf(reason)).contains("超出当日真实下单名义额度"));
    }

    @Test
    @DisplayName("页面手动开启：yml 默认关闭也能就绪并放行 take，页面关闭后立即拒绝")
    void manualEnableOverridesConfiguredDefault() {
        OkxProperties props = properties(false, 100d);
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(props, repo);
        ScreenerRealOrderService svc = service(props, sw);

        assertThat(svc.status()).containsEntry("realEnabled", false).containsEntry("realEnabledSource", "CONFIG");

        Map<String, Object> enabled = svc.setRealEnabled(true, "alice", ScreenerRealSwitchService.CONFIRM_ENABLE);
        verify(repo).upsert(ScreenerRealSwitchService.KEY, "true", "页面手动开启真实开单", "alice");
        assertThat(enabled).containsEntry("realEnabled", true).containsEntry("realEnabledConfigured", false)
                .containsEntry("realEnabledOverride", true).containsEntry("realEnabledSource", "PAGE")
                .containsEntry("ready", true).containsEntry("confirmPhrase", "CONFIRM-ENABLE-REAL-ORDER");
        assertThat(svc.take(SIGNAL_ID, null)).isNotNull();

        Map<String, Object> disabled = svc.setRealEnabled(false, "bob", null);
        verify(repo).upsert(ScreenerRealSwitchService.KEY, "false", "页面手动关闭真实开单", "bob");
        assertThat(disabled).containsEntry("realEnabled", false).containsEntry("realEnabledSource", "PAGE")
                .containsEntry("ready", false);
        assertThatThrownBy(() -> svc.take(SIGNAL_ID, null))
                .isInstanceOf(ConflictException.class).hasMessageContaining("页面手动开关已关闭");
    }

    @Test
    @DisplayName("手动开启必须带确认口令；口令错误不落库不生效")
    void manualEnableRequiresConfirmPhrase() {
        OkxProperties props = properties(false, 100d);
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(props, repo);
        ScreenerRealOrderService svc = service(props, sw);
        assertThatThrownBy(() -> svc.setRealEnabled(true, "alice", "wrong"))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("CONFIRM-ENABLE-REAL-ORDER");
        assertThatThrownBy(() -> svc.setRealEnabled(null, "alice", null))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("enabled");
        verify(repo, never()).upsert(anyString(), anyString(), anyString(), anyString());
        assertThat(svc.status()).containsEntry("realEnabled", false).containsEntry("realEnabledSource", "CONFIG");
    }

    // ---------------------------------------------------------------- fixtures

    private ScreenerRealOrderService service(boolean realEnabled, double maxDailyNotionalUsd) {
        OkxProperties props = properties(realEnabled, maxDailyNotionalUsd);
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(props, mock(RuntimeSettingRepository.class));
        return service(props, sw);
    }

    private ScreenerRealOrderService service(OkxProperties props, ScreenerRealSwitchService sw) {
        return new ScreenerRealOrderService(signals, realBots, shadow, strategies, botService, dcaBotService, gate,
                tradeClient, props, sw, new ObjectMapper(),
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private static OkxProperties properties(boolean realEnabled, double maxDailyNotionalUsd) {
        OkxProperties d = OkxProperties.defaults();
        OkxProperties.Strategy st = d.strategy();
        OkxProperties.Strategy.Screener base = st.screener();
        OkxProperties.Strategy.Screener screener = new OkxProperties.Strategy.Screener(base.enabled(),
                base.intervalMs(), base.topN(), base.maxPositions(), base.capitalUsd(), base.entryRule(),
                base.ttlMs(), base.weights(), realEnabled, STRATEGY_ID, 0d, 2, 2, 5);
        OkxProperties.Strategy.Trading trading = new OkxProperties.Strategy.Trading(true, "REAL", null, null, null,
                0.0005d, 0.0002d, 2d, 50, 50, 0d, maxDailyNotionalUsd, false,
                new OkxProperties.Strategy.Trading.DailyBatch(false, "0 30 8 * * *"));
        return new OkxProperties(d.baseUrl(), d.connectTimeoutMs(), d.readTimeoutMs(), d.userAgent(), d.retry(),
                d.rateLimit(), d.backfill(), d.sync(), d.schedule(), d.apiLog(), d.db(),
                new OkxProperties.Strategy(st.enabled(), st.shadow(), st.health(), st.backtest(), trading, screener));
    }

    private static GateReport allowed() {
        return new GateReport("REAL", true, List.of(), List.of(), Map.of("usedTodayUsd", 0d));
    }

    private static EntrySignalRow signal(long id, String instId, String side) {
        return new EntrySignalRow(id, 9L, instId, side, "ALWAYS_IN", 88d, 1, 100d, NOW, 900_000L,
                EntrySignalRow.PENDING, null, null);
    }

    private static ScreenRealBotRow realBot(long id, long signalId, String status, String algoId) {
        return new ScreenRealBotRow(id, signalId, 9L, INST, "LONG", status, algoId, STRATEGY_ID, 0.4d, 0.4d,
                1.6d, 8d, "{}", "{}", "{}", null, NOW, NOW);
    }

    private static Map<String, Object> preview(String side, double notionalUsd) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("side", side);
        params.put("initOrdAmt", 0.4d);
        params.put("safetyOrdAmt", 0.4d);
        params.put("investmentUsd", 1.6d);
        params.put("notionalUsd", notionalUsd);
        params.put("minSz", 1d);
        params.put("leverage", 5d);
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("params", params);
        preview.put("body", Map.of("direction", "LONG".equals(side) ? "long" : "short"));
        preview.put("directionGate", Map.of("allowed", true));
        return preview;
    }
}
