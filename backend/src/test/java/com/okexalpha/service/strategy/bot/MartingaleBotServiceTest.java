package com.okexalpha.service.strategy.bot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import java.util.List;
import java.util.Map;

import com.okexalpha.client.OkxApiException;
import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.strategy.engine.StrategyParams;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 官方合约马丁机器人（contract_dca）参数映射的口径测试。
 *
 * <p>重点是把本地参数翻译成官方字段时不能串味：官方 tpPct/slPct 是「价格百分比」，
 * 而本地 stopLossPct 是「亏掉已用保证金的百分比」，杠杆 > 1 时必须除以杠杆折算。</p>
 */
class MartingaleBotServiceTest {

    private static StrategyParams params(int leverage) {
        return new StrategyParams("long", 100d, leverage, 3, 3d, 1.5d, 2d, 20d, 48,
                0.0005d, 0.0002d, 0.01d, 2d, 800d);
    }

    @Test
    @DisplayName("止损折算：杠杆 1 时与本地「保证金百分比」重合")
    void slPctEqualsLocalPercentageAtLeverageOne() {
        assertThat(MartingaleBotService.slPct(params(1))).isCloseTo(0.2d, Offset.offset(1e-12));
    }

    @Test
    @DisplayName("止损折算：杠杆 3 时 20% 保证金 = 6.67% 价格跌幅")
    void slPctDividesByLeverage() {
        assertThat(MartingaleBotService.slPct(params(3))).isCloseTo(0.2d / 3d, Offset.offset(1e-12));
    }

    @Test
    @DisplayName("机器人总投入保证金按 volMult 几何累加：2 + 3 + 4.5")
    void investmentSumsLayersGeometrically() {
        assertThat(MartingaleBotService.investmentUsd(2d, 3d, 2, 1.5d))
                .isCloseTo(9.5d, Offset.offset(1e-9));
    }

    @Test
    @DisplayName("不加仓时总投入就是首单金额")
    void investmentWithoutLayersIsInitialOrder() {
        assertThat(MartingaleBotService.investmentUsd(2d, 0d, 0, 1.5d)).isCloseTo(2d, Offset.offset(1e-9));
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String INST = "ARX-USDT-SWAP";

    /** 每张名义 1.7U、最小 1 张 → 首单先按 2U 下限发出，被官方拒后抬到 2×1.7=3.4U。 */
    private static MinOrderRow minOrder() {
        return new MinOrderRow(INST, "SWAP", "USDT", 10d, "ARX", 1d, 1d, 1d, 0.0001d, 0.17d,
                1.7d, 1.7d, 1d, true, null);
    }

    private static JsonNode created(String algoId) {
        return MAPPER.readTree("{\"algoId\":\"" + algoId + "\",\"sCode\":\"0\",\"sMsg\":\"\"}");
    }

    @Test
    @DisplayName("首单金额被官方拒绝时抬高金额重试，取被接受的金额与 algoId")
    void retriesWithHigherInitOrdAmtWhenExchangeRejectsMinimum() {
        OkxTradeClient tradeClient = Mockito.mock(OkxTradeClient.class);
        ShadowRepository shadowRepository = Mockito.mock(ShadowRepository.class);
        StrategyRepository strategyRepository = Mockito.mock(StrategyRepository.class);
        ShadowEngine shadowEngine = Mockito.mock(ShadowEngine.class);
        given(shadowRepository.findMinOrder(INST)).willReturn(minOrder());
        given(shadowEngine.defaultParams()).willReturn(params(1));
        given(tradeClient.createDcaBot(any()))
                .willThrow(new OkxApiException(OkxApiException.Kind.UPSTREAM_ERROR, "1", 200, "okx trade error 1: ", null))
                .willReturn(List.of(created("4124804902344380416")));
        MartingaleBotService service = new MartingaleBotService(tradeClient, shadowRepository, strategyRepository,
                shadowEngine);

        Map<String, Object> out = service.create(INST, null, null);

        assertThat(out.get("algoId")).isEqualTo("4124804902344380416");
        @SuppressWarnings("unchecked")
        Map<String, Object> paramsMap = (Map<String, Object>) out.get("params");
        assertThat(paramsMap.get("initOrdAmt")).isEqualTo("3.4");

        ArgumentCaptor<Map<String, Object>> bodies = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(tradeClient, Mockito.times(2)).createDcaBot(bodies.capture());
        assertThat(bodies.getAllValues().get(0).get("initOrdAmt")).isEqualTo("2");
        assertThat(bodies.getAllValues().get(1).get("initOrdAmt")).isEqualTo("3.4");
    }

    @Test
    @DisplayName("四档金额都被拒绝时抛出最后一次官方错误")
    void throwsLastErrorWhenAllEscalationsFail() {
        OkxTradeClient tradeClient = Mockito.mock(OkxTradeClient.class);
        ShadowRepository shadowRepository = Mockito.mock(ShadowRepository.class);
        StrategyRepository strategyRepository = Mockito.mock(StrategyRepository.class);
        ShadowEngine shadowEngine = Mockito.mock(ShadowEngine.class);
        given(shadowRepository.findMinOrder(INST)).willReturn(minOrder());
        given(shadowEngine.defaultParams()).willReturn(params(1));
        given(tradeClient.createDcaBot(any()))
                .willThrow(new OkxApiException(OkxApiException.Kind.UPSTREAM_ERROR, "1", 200, "okx trade error 1: ", null));
        MartingaleBotService service = new MartingaleBotService(tradeClient, shadowRepository, strategyRepository,
                shadowEngine);

        assertThatThrownBy(() -> service.create(INST, null, null))
                .isInstanceOf(OkxApiException.class)
                .hasMessageContaining("okx trade error 1");

        Mockito.verify(tradeClient, Mockito.times(4)).createDcaBot(any());
    }
}
