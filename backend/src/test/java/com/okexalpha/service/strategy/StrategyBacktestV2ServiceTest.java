package com.okexalpha.service.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.BacktestService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.engine.ParamRanges;
import com.okexalpha.web.dto.BacktestRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;

/** Contract tests for the V2 backtest orchestration boundary. */
class StrategyBacktestV2ServiceTest {

    private static final String SERVICE = "com.okexalpha.service.strategy.StrategyBacktestV2Service";
    private static final String REQUEST = "com.okexalpha.web.dto.StrategyBacktestV2Request";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("V2 exposes the preset catalog and rejects an unknown preset")
    void exposesPresetsAndValidatesPresetKey() throws Exception {
        Class<?> serviceType = loadService();
        Method presets = serviceType.getMethod("presets");
        assertThat(presets.getReturnType()).isAssignableTo(Map.class);

        Class<?> requestType = loadRequest();
        Constructor<?> ctor = requestType.getDeclaredConstructors()[0];
        Object request = requestWithPreset(ctor, "does-not-exist");
        Method validate = serviceType.getMethod("validate", requestType);

        Object service = serviceType.getDeclaredConstructor().newInstance();
        assertThatThrownBy(() -> validate.invoke(service, request))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("unknown preset: does-not-exist");
    }

    @Test
    @DisplayName("reconciliation summary has explicit run, account, and bot sections")
    void reconciliationSummaryHasStableSections() throws Exception {
        Class<?> serviceType = loadService();
        Method summary = serviceType.getMethod("reconciliationSummary", Long.class);

        Object service = serviceType.getDeclaredConstructor().newInstance();
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) summary.invoke(service, new Object[] { null });

        assertThat(result).containsKeys("run", "account", "bots", "reconciliation");
        assertThat(result.get("reconciliation")).isInstanceOf(Map.class);
    }

    @Test
    @DisplayName("reconciliation accepts an instrument and exposes market evidence")
    void reconciliationIncludesMarketEvidenceContract() throws Exception {
        Class<?> serviceType = loadService();
        Method summary = serviceType.getMethod("reconciliationSummary", Long.class, String.class);

        Object service = serviceType.getDeclaredConstructor().newInstance();
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) summary.invoke(service, null, "BTC-USDT-SWAP");

        assertThat(result).containsKey("marketEvidence");
        @SuppressWarnings("unchecked")
        Map<String, Object> evidence = (Map<String, Object>) result.get("marketEvidence");
        assertThat(evidence).containsEntry("instId", "BTC-USDT-SWAP");
        assertThat(evidence).containsEntry("lookbackDays", 30);
    }

    @Test
    @DisplayName("reconciliation selects an ongoing bot and groups its cycles")
    void reconciliationSelectsBotAndGroupsCycles() throws Exception {
        AccountService account = mock(AccountService.class);
        MartingaleBotService bot = mock(MartingaleBotService.class);
        when(account.positions("SWAP")).thenReturn(envelope(List.of(Map.of("instId", "BTC-USDT-SWAP"))));
        when(account.positionsHistory("SWAP", 100)).thenReturn(envelope(List.of()));
        when(account.fills("SWAP", 100)).thenReturn(envelope(List.of()));
       when(bot.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).thenReturn(List.of(
                MAPPER.readTree("{\"algoId\":\"a1\",\"instId\":\"BTC-USDT-SWAP\"}")));
       when(bot.positions("a1")).thenReturn(List.of(
                MAPPER.readTree("{\"algoId\":\"a1\",\"instId\":\"BTC-USDT-SWAP\",\"pos\":\"2\"}")));
       when(bot.subOrders("a1")).thenReturn(List.of(
                MAPPER.readTree("{\"cycleId\":\"1\",\"currentCycle\":false,\"ordId\":\"o1\"}"),
                MAPPER.readTree("{\"cycleId\":\"2\",\"currentCycle\":true,\"ordId\":\"o2\"}")));

        StrategyBacktestV2Service service = new StrategyBacktestV2Service(null, account, bot);
        Map<String, Object> result = service.reconciliationSummary(null, "BTC-USDT-SWAP");

        assertThat(result).containsEntry("selectedAlgoId", "a1");
        assertThat(result).containsKey("botPosition").containsKey("botCycles");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cycles = (List<Map<String, Object>>) result.get("botCycles");
        assertThat(cycles).hasSize(2);
        assertThat(cycles.get(0)).containsEntry("cycleId", "1").containsEntry("ended", true)
                .containsEntry("current", false);
        assertThat(cycles.get(1)).containsEntry("cycleId", "2").containsEntry("ended", false)
                .containsEntry("current", true);
    }

    @Test
    @DisplayName("reconciliation reports bot query failures as gaps")
    void reconciliationReportsBotQueryFailures() {
        AccountService account = mock(AccountService.class);
        MartingaleBotService bot = mock(MartingaleBotService.class);
        when(account.positions("SWAP")).thenReturn(envelope(List.of()));
        when(account.positionsHistory("SWAP", 100)).thenReturn(envelope(List.of()));
        when(account.fills("SWAP", 100)).thenReturn(envelope(List.of()));
       when(bot.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).thenReturn(List.of(
                json("{\"algoId\":\"a1\",\"instId\":\"BTC-USDT-SWAP\"}")));
        when(bot.positions("a1")).thenThrow(new IllegalStateException("position down"));
        when(bot.subOrders("a1")).thenThrow(new IllegalStateException("orders down"));

        Map<String, Object> result = new StrategyBacktestV2Service(null, account, bot)
                .reconciliationSummary(null, "BTC-USDT-SWAP");

        @SuppressWarnings("unchecked")
        List<String> gaps = (List<String>) result.get("gaps");
        assertThat(gaps).anyMatch(gap -> gap.contains("bot positions query failed"));
        assertThat(gaps).anyMatch(gap -> gap.contains("bot subOrders query failed"));
        assertThat(result).containsEntry("status", "partial");
    }

    @Test
    @DisplayName("reconciliation marks an empty evidence window as partial")
    void reconciliationMarksEmptyEvidenceWindowPartial() {
        AccountService account = mock(AccountService.class);
        MartingaleBotService bot = mock(MartingaleBotService.class);
        when(account.positions("SWAP")).thenReturn(envelope(List.of()));
        when(account.positionsHistory("SWAP", 100)).thenReturn(envelope(List.of()));
        when(account.fills("SWAP", 100)).thenReturn(envelope(List.of()));
        when(bot.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).thenReturn(List.of());

        Map<String, Object> result = new StrategyBacktestV2Service(null, account, bot)
                .reconciliationSummary(null, "BTC-USDT-SWAP");

        assertThat(result).containsEntry("status", "partial");
        @SuppressWarnings("unchecked")
        List<String> gaps = (List<String>) result.get("gaps");
        assertThat(gaps).anyMatch(gap -> gap.contains("no matching OKX rows"));
    }

    private static Map<String, Object> envelope(List<?> items) {
        return Map.of("ok", true, "items", items);
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    @DisplayName("submit maps the V2 ladder into a fixed robot parameter range")
    void submitUsesWorkbenchLadderAndSpacingMultiplier() throws Exception {
        Class<?> serviceType = loadService();
        Class<?> requestType = loadRequest();
        Constructor<?> ctor = requestType.getDeclaredConstructors()[0];
        Object request = requestWithLadder(ctor);
        BacktestService backtest = mock(BacktestService.class);
        when(backtest.submit(any(BacktestRequest.class))).thenReturn(42L);
        Object service = serviceType.getConstructor(BacktestService.class,
                Class.forName("com.okexalpha.service.account.AccountService"),
                Class.forName("com.okexalpha.service.strategy.bot.MartingaleBotService"))
                .newInstance(backtest, null, null);

        Method submit = serviceType.getMethod("submit", requestType);
        submit.invoke(service, request);

        ArgumentCaptor<BacktestRequest> captured = ArgumentCaptor.forClass(BacktestRequest.class);
        verify(backtest).submit(captured.capture());
        BacktestRequest mapped = captured.getValue();
        ParamRanges ranges = mapped.ranges();
        assertThat(ranges.maxLayers()).isEqualTo(new ParamRanges.Range(4d, 4d, 1d));
        assertThat(ranges.layerStepPct()).isEqualTo(new ParamRanges.Range(1.5d, 1.5d, 0.1d));
        assertThat(ranges.layerScale()).isEqualTo(new ParamRanges.Range(1.25d, 1.25d, 0.1d));
        assertThat(ranges.sides()).containsExactly("long");
        assertThat(mapped.pxStepsMult()).isEqualTo(2d);
        assertThat(mapped.marginUsd()).isEqualTo(25d);
    }

    private static Class<?> loadService() {
        try {
            return Class.forName(SERVICE);
        } catch (ClassNotFoundException ex) {
            throw new AssertionError("missing V2 service: " + SERVICE, ex);
        }
    }

    private static Class<?> loadRequest() {
        try {
            return Class.forName(REQUEST);
        } catch (ClassNotFoundException ex) {
            throw new AssertionError("missing V2 request: " + REQUEST, ex);
        }
    }

    private static Object requestWithPreset(Constructor<?> ctor, String preset) throws Exception {
        Class<?>[] parameterTypes = ctor.getParameterTypes();
        Object[] values = new Object[parameterTypes.length];
        for (int i = 0; i < parameterTypes.length; i++) {
            if (parameterTypes[i] == String.class) {
                values[i] = preset;
                break;
            }
        }
        return ctor.newInstance(values);
    }

    private static Object requestWithLadder(Constructor<?> ctor) throws Exception {
        Object[] values = new Object[ctor.getParameterCount()];
        values[0] = "balanced";
        values[1] = "BTC-USDT-SWAP";
        values[2] = "long";
        values[3] = 100d;
        values[4] = 1.5d;
        values[5] = 2d;
        values[6] = 3;
        values[7] = 1d;
        values[8] = 1.25d;
        values[9] = 1d;
        values[10] = 1d;
        values[18] = 25d;
        return ctor.newInstance(values);
    }
}
