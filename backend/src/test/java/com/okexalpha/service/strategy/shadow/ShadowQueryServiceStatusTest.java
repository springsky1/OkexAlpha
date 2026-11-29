package com.okexalpha.service.strategy.shadow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;

/**
 * status 接口的账本盈亏契约：总盈亏 = 已实现 + 未实现，且四个字段平铺在 data 里。
 *
 * <p>纯单元测试：仓库 / 引擎 / 体检全部 mock，不起 Spring、不连库、不联网。</p>
 */
class ShadowQueryServiceStatusTest {

    private ShadowRepository repository;
    private StrategyRepository strategyRepository;
    private com.okexalpha.repository.BacktestRepository backtestRepository;
    private com.okexalpha.repository.AutopilotRepository autopilotRepository;
    private ShadowQueryService service;

    @BeforeEach
    void setUp() {
        repository = mock(ShadowRepository.class);
        strategyRepository = mock(StrategyRepository.class);
        backtestRepository = mock(com.okexalpha.repository.BacktestRepository.class);
        autopilotRepository = mock(com.okexalpha.repository.AutopilotRepository.class);
        service = new ShadowQueryService(repository, mock(ShadowEngine.class), mock(HealthCheckEngine.class),
                mock(OkxApiClient.class), strategyRepository, backtestRepository, autopilotRepository);
    }

    @Test
    @DisplayName("status 平铺 realizedPnlUsd / unrealizedPnlUsd / totalPnlUsd / closedPositions")
    void statusExposesLedgerPnl() {
        given(repository.pnlSummary())
                .willReturn(new ShadowRepository.PnlSummary(-10663.27d, -34.46d, -10697.73d, 400));

        Map<String, Object> st = service.status();

        assertThat(st).containsEntry("realizedPnlUsd", -10663.27d)
                .containsEntry("unrealizedPnlUsd", -34.46d)
                .containsEntry("closedPositions", 400);
        double realized = (Double) st.get("realizedPnlUsd");
        double unrealized = (Double) st.get("unrealizedPnlUsd");
        assertThat((Double) st.get("totalPnlUsd")).isCloseTo(realized + unrealized, within(1e-9));
    }

    @Test
    @DisplayName("仓库返回 null（mock/异常）时四个字段回落 0，不抛 NPE")
    void statusFallsBackToZero() {
        given(repository.pnlSummary()).willReturn(null);

        Map<String, Object> st = service.status();

        assertThat(st).containsEntry("realizedPnlUsd", 0d)
                .containsEntry("unrealizedPnlUsd", 0d)
                .containsEntry("totalPnlUsd", 0d)
                .containsEntry("closedPositions", 0);
    }

    @Test
    @DisplayName("resetLedger：先停运行中策略，再清账本/回测/寻优历史，最后写排期基准记录")
    void resetLedgerStopsStrategiesBeforeClearingAndPinsSchedule() {
        given(strategyRepository.runningIds()).willReturn(java.util.List.of(12L, 13L, 14L, 15L));
        given(strategyRepository.stopIds(java.util.List.of(12L, 13L, 14L, 15L))).willReturn(4);
        given(repository.clearLedger()).willReturn(java.util.Map.of("orders", 1555L, "positions", 200L,
                "healthChecks", 900L, "portfolioSnapshots", 30L, "realOrdersKept", 12L));
        given(backtestRepository.deleteFinishedRuns()).willReturn(9);
        given(autopilotRepository.deleteFinishedRuns()).willReturn(16);
        given(autopilotRepository.lastRun()).willReturn(new com.okexalpha.domain.AutopilotRunRow(17L, "MANUAL",
                "RUNNING", null, null, 0, 0, null, null, null, java.time.OffsetDateTime.now(), null));

        Map<String, Object> out = service.resetLedger(true);

        // 顺序：停策略必须先于清账本，否则下一轮 5s tick 会立刻重新开仓
        var order = org.mockito.Mockito.inOrder(strategyRepository, repository, backtestRepository,
                autopilotRepository);
        order.verify(strategyRepository).stopIds(java.util.List.of(12L, 13L, 14L, 15L));
        order.verify(repository).clearLedger();
        order.verify(backtestRepository).deleteFinishedRuns();
        order.verify(autopilotRepository).deleteFinishedRuns();
        order.verify(autopilotRepository).insertRun("MANUAL");

        assertThat(out).containsEntry("stoppedStrategies", 4)
                .containsEntry("deletedBacktestRuns", 9)
                .containsEntry("deletedAutopilotRuns", 16)
                .containsEntry("scheduleBaseRunId", 17L);
    }

    @Test
    @DisplayName("resetLedger：keepScheduleBase=false 时不写排期基准")
    void resetLedgerWithoutScheduleBase() {
        given(strategyRepository.runningIds()).willReturn(java.util.List.of());
        given(repository.clearLedger()).willReturn(java.util.Map.of("orders", 0L));

        Map<String, Object> out = service.resetLedger(false);

        org.mockito.Mockito.verify(autopilotRepository, org.mockito.Mockito.never()).insertRun("MANUAL");
        assertThat(out).containsEntry("scheduleBaseRunId", null);
    }
}
