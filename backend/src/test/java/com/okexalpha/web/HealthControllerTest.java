package com.okexalpha.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.service.strategy.health.HealthQueryService;
import com.okexalpha.service.strategy.health.HealthRunService;
import com.okexalpha.service.strategy.health.PositionDisposalService;
import com.okexalpha.web.dto.ApiResponse;

/**
 * V3 接口的薄壳：这里只验证「参数透传 + 包成 code=0」，业务口径不重复测。
 * 但有一条必须钉住：/run 的返回值字段名是前端契约的一部分，改名会让页面静默显示空白。
 */
class HealthControllerTest {

    private HealthQueryService service;
    private PositionDisposalService disposal;
    private HealthController controller;

    @BeforeEach
    void setUp() {
        service = mock(HealthQueryService.class);
        disposal = mock(PositionDisposalService.class);
        controller = new HealthController(service, disposal);
    }

    @Test
    @DisplayName("rules 包成 code=0 的 ApiResponse")
    void rulesWrapsServiceResult() {
        List<Map<String, Object>> payload = List.of(Map.of("id", "POS_LIQ_PROXIMITY"));
        given(service.ruleCatalog()).willReturn(payload);

        ApiResponse<List<Map<String, Object>>> response = controller.rules();

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data()).isSameAs(payload);
    }

    @Test
    @DisplayName("coins / bots / system 直接透传")
    void viewsPassThrough() {
        given(service.coins()).willReturn(List.of());
        given(service.bots()).willReturn(List.of());
        given(service.system()).willReturn(Map.of("lastRunAtMs", 0L));

        assertThat(controller.coins().data()).isEmpty();
        assertThat(controller.bots().data()).isEmpty();
        assertThat(controller.system().data()).containsEntry("lastRunAtMs", 0L);
    }

    @Test
    @DisplayName("detail 用路径参数调 service")
    void detailPassesPathParam() {
        assertThat(controller.coin("BTC-USDT-SWAP").code()).isEqualTo("0");
        assertThat(controller.bot("algo-1").code()).isEqualTo("0");
        verify(service).coin("BTC-USDT-SWAP");
        verify(service).bot("algo-1");
    }

    @Test
    @DisplayName("verdicts 四个查询参数全部透传")
    void verdictsPassThroughFilters() {
        given(service.verdicts("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY", 20)).willReturn(List.of());

        controller.verdicts("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY", 20);

        verify(service).verdicts("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY", 20);
    }

    @Test
    @DisplayName("accuracy 透传天数")
    void accuracyPassesDays() {
        given(service.accuracy(7)).willReturn(List.of());

        controller.accuracy(7);

        verify(service).accuracy(7);
    }

    @Test
    @DisplayName("/run 的字段名是前端契约，必须与 RunResult 一一对应")
    void runExposesEveryField() {
        given(service.run()).willReturn(new HealthRunService.RunResult(3, 1, 26, 0, 1, 2, 1, 0, false, 394L,
                "币 3 · 机器人 1 · 结论 26"));

        Map<String, Object> body = controller.run().data();

        assertThat(body).containsEntry("coins", 3)
                .containsEntry("bots", 1)
                .containsEntry("rules", 26)
                .containsEntry("critical", 0)
                .containsEntry("warn", 1)
                .containsEntry("warnEffective", 2)
                .containsEntry("watch", 1)
                .containsEntry("unknown", 0)
                .containsEntry("blocking", false)
                .containsEntry("durationMs", 394L)
                .containsEntry("summary", "币 3 · 机器人 1 · 结论 26");
    }
}
