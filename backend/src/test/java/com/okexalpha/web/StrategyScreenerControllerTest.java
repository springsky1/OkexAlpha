package com.okexalpha.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;
import com.okexalpha.service.strategy.screener.EntrySignalService;
import com.okexalpha.service.strategy.screener.ScreenerRealOrderService;
import com.okexalpha.service.strategy.screener.ScreenerService;
import com.okexalpha.web.dto.ApiResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * 筛选接口的薄壳回归：参数透传 + 字段名契约。
 * 字段名是前端 ScreenerView 的读法（snapshot.id / rows[].instId / signals[].status），改名会让页面静默空白。
 */
class StrategyScreenerControllerTest {

    private ScreenerService screenerService;
    private EntrySignalService entrySignalService;
    private ScreenerRealOrderService realOrderService;
    private StrategyScreenerController controller;

    @BeforeEach
    void setUp() {
        screenerService = mock(ScreenerService.class);
        entrySignalService = mock(EntrySignalService.class);
        realOrderService = mock(ScreenerRealOrderService.class);
        controller = new StrategyScreenerController(screenerService, entrySignalService, realOrderService,
                new ObjectMapper());
    }

    private static ScreenSnapshotRow snapshot() {
        return new ScreenSnapshotRow(7L, "SCR-1-abcd1234", 1_700_000_000_000L, 42, 9, 33,
                "{\"turnover\":0.35,\"bounce\":-0.1}",
                "{\"topN\":10,\"entryRule\":\"ALWAYS_IN\"}");
    }

    private static ScreenRow passedRow() {
        return new ScreenRow(1L, 7L, "BTC-USDT-SWAP", 82.5d, 1, true, null,
                "{\"rawScore\":12.3,\"normalizedScore\":82.5}");
    }

    private static ScreenRow rejectedRow() {
        return new ScreenRow(2L, 7L, "DOGE-USDT-SWAP", null, null, false, "TOO_ILLIQUID", null);
    }

    private static EntrySignalRow pendingSignal() {
        return new EntrySignalRow(11L, 7L, "BTC-USDT-SWAP", "LONG", "ALWAYS_IN", 82.5d, 1, 61_000d,
                1_700_000_000_000L, 900_000L, "PENDING", null, null);
    }

    @Test
    @DisplayName("latest 有快照时包出 snapshot meta 与 rows")
    void latestExposesSnapshotAndRows() {
        given(screenerService.latestSnapshot()).willReturn(Optional.of(snapshot()));
        given(screenerService.rows(7L, true, 100)).willReturn(List.of(passedRow()));

        Map<String, Object> body = controller.latest(null, null).data();

        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) body.get("snapshot");
        assertThat(meta).containsEntry("id", 7L)
                .containsEntry("runId", "SCR-1-abcd1234")
                .containsEntry("universeSize", 42)
                .containsEntry("passedCount", 9)
                .containsEntry("rejectedCount", 33);
        assertThat(meta.get("weights")).isNotNull();
        assertThat(meta.get("params")).isNotNull();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("instId", "BTC-USDT-SWAP")
                .containsEntry("score", 82.5d)
                .containsEntry("rank", 1)
                .containsEntry("passed", true)
                .containsEntry("rejectCode", null);
        assertThat(body).containsEntry("count", 1);
    }

    @Test
    @DisplayName("没有快照时返回空壳 + 提示，不抛异常")
    void latestWithoutSnapshotReturnsEmptyBody() {
        given(screenerService.latestSnapshot()).willReturn(Optional.empty());

        Map<String, Object> body = controller.latest(null, null).data();

        assertThat(body).containsEntry("snapshot", null).containsEntry("count", 0);
        assertThat(body.get("rows")).asList().isEmpty();
        assertThat(String.valueOf(body.get("notice"))).contains("screener/run");
        verify(screenerService, never()).rows(anyLong(), anyBoolean(), anyInt());
    }

    @Test
    @DisplayName("latest 的 passedOnly 默认 true，显式 false 能透传")
    void latestPassesPassedOnlyFlag() {
        given(screenerService.latestSnapshot()).willReturn(Optional.of(snapshot()));
        given(screenerService.rows(7L, false, 500)).willReturn(List.of());

        controller.latest(500, false);

        verify(screenerService).rows(7L, false, 500);
    }

    @Test
    @DisplayName("latest 的 limit 走 PageArgs 上限 500")
    void latestClampsLimit() {
        given(screenerService.latestSnapshot()).willReturn(Optional.of(snapshot()));
        given(screenerService.rows(7L, true, 500)).willReturn(List.of());

        controller.latest(10_000, true);

        verify(screenerService).rows(7L, true, 500);
    }

    @Test
    @DisplayName("rows 按 snapshotId 取明细，落选行带原因码且无 components")
    void rowsExposesRejectCode() {
        given(screenerService.rows(7L, false, 200)).willReturn(List.of(passedRow(), rejectedRow()));

        Map<String, Object> body = controller.rows(7L, null, false).data();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("rows");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(1)).containsEntry("instId", "DOGE-USDT-SWAP")
                .containsEntry("passed", false)
                .containsEntry("rejectCode", "TOO_ILLIQUID")
                .containsEntry("score", null)
                .containsEntry("components", null);
        assertThat(body).containsEntry("count", 2).containsEntry("snapshot", null);
    }

    @Test
    @DisplayName("run 带出 signals 与 elapsedMs")
    void runExposesSignalsAndElapsed() {
        given(screenerService.runOnce("manual")).willReturn(
                new ScreenerService.RunResult(snapshot(), List.of(passedRow()), List.of(pendingSignal()), 812L));

        Map<String, Object> body = controller.run().data();

        assertThat(body).containsEntry("elapsedMs", 812L).containsEntry("count", 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> signals = (List<Map<String, Object>>) body.get("signals");
        assertThat(signals).hasSize(1);
        assertThat(signals.get(0)).containsEntry("id", 11L)
                .containsEntry("instId", "BTC-USDT-SWAP")
                .containsEntry("side", "LONG")
                .containsEntry("status", "PENDING")
                .containsEntry("ttlMs", 900_000L);
    }

    @Test
    @DisplayName("signals 透传 status 与 limit，并给出 count")
    void signalsPassThroughFilters() {
        given(entrySignalService.recent("TAKEN", 50)).willReturn(List.of(pendingSignal()));

        Map<String, Object> body = controller.signals("TAKEN", 50).data();

        verify(entrySignalService).recent("TAKEN", 50);
        assertThat(body).containsEntry("count", 1);
    }

    @Test
    @DisplayName("take 把 signal / position / gate 原样交给前端")
    void takeExposesPositionAndGate() {
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("id", 99L);
        position.put("instId", "BTC-USDT-SWAP");
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("mode", "SHADOW");
        gate.put("blockers", List.of("模式为 SHADOW"));
        given(entrySignalService.take(11L))
                .willReturn(new EntrySignalService.TakeResult(pendingSignal(), position, gate));

        Map<String, Object> body = controller.take(11L).data();

        assertThat(body.get("position")).isSameAs(position);
        assertThat(body.get("gate")).isSameAs(gate);
        @SuppressWarnings("unchecked")
        Map<String, Object> signal = (Map<String, Object>) body.get("signal");
        assertThat(signal).containsEntry("id", 11L).containsEntry("status", "PENDING");
    }

    @Test
    @DisplayName("weights/params/components 里坏 JSON 返回 null 而不是让接口 500")
    void brokenJsonDegradesToNull() {
        ScreenSnapshotRow broken = new ScreenSnapshotRow(8L, "SCR-2", 1L, 1, 1, 0, "not-json", null);
        given(screenerService.latestSnapshot()).willReturn(Optional.of(broken));
        given(screenerService.rows(8L, true, 100)).willReturn(List.of());

        Map<String, Object> body = controller.latest(null, true).data();

        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) body.get("snapshot");
        assertThat(meta.get("weights")).isNull();
        assertThat(meta.get("params")).isNull();
    }

    @Test
    @DisplayName("POST /real/enabled 透传 enabled/actor/confirm 并返回最新状态")
    void realEnabledDelegatesToService() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("realEnabled", true);
        given(realOrderService.setRealEnabled(true, "alice", "CONFIRM-ENABLE-REAL-ORDER")).willReturn(status);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", true);
        body.put("actor", "alice");
        body.put("confirm", "CONFIRM-ENABLE-REAL-ORDER");

        ApiResponse<Map<String, Object>> resp = controller.realEnabled(body);

        assertThat(resp.data()).isSameAs(status);
        verify(realOrderService).setRealEnabled(true, "alice", "CONFIRM-ENABLE-REAL-ORDER");
    }
}
