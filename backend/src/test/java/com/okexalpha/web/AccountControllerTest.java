package com.okexalpha.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.account.ExchangeMirrorService;
import com.okexalpha.service.strategy.running.RunningEquitySampler;
import com.okexalpha.service.strategy.running.RunningOrderService;
import com.okexalpha.web.dto.ApiResponse;

/** 账户控制器只是薄壳：包成 ApiResponse 并原样透传参数。 */
class AccountControllerTest {

    private AccountService accountService;
    private ExchangeMirrorService exchangeMirrorService;
    private RunningOrderService runningOrderService;
    private RunningEquitySampler runningEquitySampler;
    private AccountController controller;

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        exchangeMirrorService = mock(ExchangeMirrorService.class);
        runningOrderService = mock(RunningOrderService.class);
        runningEquitySampler = mock(RunningEquitySampler.class);
        controller = new AccountController(accountService, exchangeMirrorService, runningOrderService,
                runningEquitySampler);
    }

    @Test
    @DisplayName("summary 包成 code=0 的 ApiResponse")
    void summaryWrapsServiceResult() {
        Map<String, Object> payload = payload("configured", false);
        given(accountService.summary()).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.summary();

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.msg()).isEmpty();
        assertThat(response.data()).isSameAs(payload);
        verify(accountService).summary();
    }

    @Test
    @DisplayName("balance 包成 code=0 的 ApiResponse")
    void balanceWrapsServiceResult() {
        Map<String, Object> payload = payload("totalEq", "12.5");
        given(accountService.balance()).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.balance();

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data()).isSameAs(payload);
    }

    @Test
    @DisplayName("positions 把 instType 原样透传（归一化由 service 负责）")
    void positionsPassThroughInstType() {
        Map<String, Object> payload = payload("instType", "SWAP");
        given(accountService.positions("SWAP")).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.positions("SWAP");

        assertThat(response.data()).isSameAs(payload);
        verify(accountService).positions("SWAP");
    }

    @Test
    @DisplayName("positions 允许省略 instType")
    void positionsAllowsNullInstType() {
        given(accountService.positions(null)).willReturn(payload("instType", "SWAP"));

        assertThat(controller.positions(null).code()).isEqualTo("0");
        verify(accountService).positions(null);
    }

    @Test
    @DisplayName("orders 四个查询参数全部透传")
    void ordersPassThroughAllArguments() {
        Map<String, Object> payload = payload("state", "pending");
        given(accountService.orders("pending", "SWAP", "BTC-USDT-SWAP", 20)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.orders("pending", "SWAP", "BTC-USDT-SWAP", 20);

        assertThat(response.data()).isSameAs(payload);
        verify(accountService).orders("pending", "SWAP", "BTC-USDT-SWAP", 20);
    }

    @Test
    @DisplayName("orders 允许全部参数省略（走 service 默认 local/50）")
    void ordersAllowsAllNulls() {
        given(accountService.orders(null, null, null, null)).willReturn(payload("state", "local"));

        assertThat(controller.orders(null, null, null, null).code()).isEqualTo("0");
        verify(accountService).orders(null, null, null, null);
    }

    // ------------------------------------------------------------ 订单中心

    @Test
    @DisplayName("positions-history 透传 instType 与 limit")
    void positionsHistoryPassesArguments() {
        Map<String, Object> payload = payload("state", "positions-history");
        given(accountService.positionsHistory("SWAP", 100)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.positionsHistory("SWAP", 100);

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data()).isSameAs(payload);
        verify(accountService).positionsHistory("SWAP", 100);
    }

    @Test
    @DisplayName("fills / bills / borrow-repay 各自透传参数")
    void fillsBillsBorrowRepayPassArguments() {
        given(accountService.fills(null, null)).willReturn(payload("state", "fills"));
        given(accountService.bills(100)).willReturn(payload("state", "bills"));
        given(accountService.borrowRepay(30, "USDT")).willReturn(payload("state", "borrow-repay"));

        assertThat(controller.fills(null, null).data()).isNotNull();
        assertThat(controller.bills(100).data()).isNotNull();
        assertThat(controller.borrowRepay(30, "USDT").data()).isNotNull();
        verify(accountService).fills(null, null);
        verify(accountService).bills(100);
        verify(accountService).borrowRepay(30, "USDT");
    }

    @Test
    @DisplayName("strategy-center 透传 state/limit/offset")
    void strategyCenterPassesArguments() {
        Map<String, Object> payload = payload("state", "all");
        given(accountService.strategyCenter("all", 50, 0)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.strategyCenter("all", 50, 0);

        assertThat(response.data()).isSameAs(payload);
        verify(accountService).strategyCenter("all", 50, 0);
    }

    @Test
    @DisplayName("POST strategy-center/{id}/status 用请求体里的 status 调 service")
    void strategyCenterStatusPassesBodyStatus() {
        Map<String, Object> payload = payload("status", "ARCHIVED");
        given(accountService.setStrategyStatus(7L, "STOPPED")).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.strategyCenterStatus(7L,
                new AccountController.StatusRequest("STOPPED"));

        assertThat(response.data()).isSameAs(payload);
        verify(accountService).setStrategyStatus(7L, "STOPPED");
    }

    @Test
    @DisplayName("POST strategy-center/{id}/status 缺少请求体时拒绝")
    void strategyCenterStatusRequiresBody() {
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> controller.strategyCenterStatus(7L, null))
                .withMessage("request body is required");
    }

    @Test
    @DisplayName("running 把 kind / limit 原样透传给聚合服务")
    void runningPassesThroughArguments() {
        Map<String, Object> payload = payload("kind", "perp");
        given(runningOrderService.running("perp", 20)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.running("perp", 20);

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data()).isSameAs(payload);
        verify(runningOrderService).running("perp", 20);
    }

    @Test
    @DisplayName("running 允许省略 kind 与 limit（默认 all / 100 由 service 决定）")
    void runningAllowsNullParameters() {
        given(runningOrderService.running(null, null)).willReturn(payload("kind", "all"));

        assertThat(controller.running(null, null).code()).isEqualTo("0");
        verify(runningOrderService).running(null, null);
    }

    @Test
    @DisplayName("running 的非法 kind 由 service 抛 IllegalArgumentException（全局处理器转 400）")
    void runningPropagatesIllegalKind() {
        given(runningOrderService.running("bogus", null))
                .willThrow(new IllegalArgumentException("kind must be one of all|perp|martingale|shadow"));

        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> controller.running("bogus", null))
                .withMessage("kind must be one of all|perp|martingale|shadow");
    }

    @Test
    @DisplayName("running/equity 把 kind / key / limit 原样透传")
    void runningEquityPassesThroughArguments() {
        Map<String, Object> payload = payload("key", "BTC-USDT-SWAP|long");
        given(runningOrderService.equity("perp", "BTC-USDT-SWAP|long", 500)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.runningEquity("perp", "BTC-USDT-SWAP|long", 500);

        assertThat(response.data()).isSameAs(payload);
        verify(runningOrderService).equity("perp", "BTC-USDT-SWAP|long", 500);
    }

    @Test
    @DisplayName("running/equity 缺 key 时由 service 抛 IllegalArgumentException（400）")
    void runningEquityRequiresKey() {
        given(runningOrderService.equity("perp", null, null))
                .willThrow(new IllegalArgumentException("key is required"));

        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> controller.runningEquity("perp", null, null))
                .withMessage("key is required");
    }

    @Test
    @DisplayName("POST running/sync 先补一个采样点，再透传 kind/limit 并回带 sampled/sampledAt")
    void runningSyncSamplesThenReloads() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "perp");
        payload.put("items", java.util.List.of());
        given(runningEquitySampler.sampleNow()).willReturn(new RunningEquitySampler.SampleTick(3, 1_700_000_000_000L));
        given(runningOrderService.running("perp", 20)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.runningSync("perp", 20);

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data()).isSameAs(payload);
        assertThat(response.data().get("sampled")).isEqualTo(3);
        assertThat(response.data().get("sampledAt")).isEqualTo(1_700_000_000_000L);
        assertThat(response.data().get("notice")).isNull();
        verify(runningEquitySampler).sampleNow();
        verify(runningOrderService).running("perp", 20);
    }

    @Test
    @DisplayName("POST running/sync 撞上另一轮采样：sampled=-1 且 notice 说明只重取列表，仍是 200")
    void runningSyncReportsBusyTick() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", "all");
        given(runningEquitySampler.sampleNow()).willReturn(new RunningEquitySampler.SampleTick(-1, 0L));
        given(runningOrderService.running(null, null)).willReturn(payload);

        ApiResponse<Map<String, Object>> response = controller.runningSync(null, null);

        assertThat(response.code()).isEqualTo("0");
        assertThat(response.data().get("sampled")).isEqualTo(-1);
        assertThat(response.data().get("sampledAt")).isNull();
        assertThat(String.valueOf(response.data().get("notice"))).contains("另一次采样正在进行");
    }

    private static Map<String, Object> payload(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }
}
