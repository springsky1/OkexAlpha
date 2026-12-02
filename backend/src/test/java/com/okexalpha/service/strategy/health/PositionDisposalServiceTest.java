package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.UnprocessableException;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthActionLogRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.sync.PositionTierService;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.HealthAction;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 处置通道的口径测试：守的是「什么情况下工具拒绝平仓」——这是本类唯一真正危险的地方。
 *
 * <p>四条闸门都必须有测试钉住：缺一条，某天就会有人在这个工具里把仓位平在強平前 3%。</p>
 */
class PositionDisposalServiceTest {

    private static final String INST = "BTC-USDT-SWAP";
    private static final String ALGO = "4124804902344380416";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OkxTradeClient tradeClient;
    private AccountService accountService;
    private PositionTierService positionTierService;
    private HealthStateRepository stateRepository;
    private HealthActionLogRepository actionLog;
    private DcaBotRepository dcaBotRepository;
    private CoinProfileService coinProfileService;
    private OkxProperties properties;

    @BeforeEach
    void setUp() {
        tradeClient = mock(OkxTradeClient.class);
        accountService = mock(AccountService.class);
        positionTierService = mock(PositionTierService.class);
        stateRepository = mock(HealthStateRepository.class);
        actionLog = mock(HealthActionLogRepository.class);
        dcaBotRepository = mock(DcaBotRepository.class);
        coinProfileService = mock(CoinProfileService.class);
        properties = tradingEnabled(OkxProperties.defaults());
        given(accountService.summary()).willReturn(Map.of("account", Map.of("posMode", "net_mode")));
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(positionTierService.mmrFor(anyString(), any(Double.class))).willReturn(OptionalDouble.of(0.005d));
    }

    private PositionDisposalService service() {
        return new PositionDisposalService(tradeClient, accountService, properties, coinProfileService,
                positionTierService, stateRepository, actionLog, dcaBotRepository);
    }

    /** 只打开交易总开关，其余配置沿用默认值（默认 mode=SHADOW，处置通道不看模式，只看 enabled）。 */
    private static OkxProperties tradingEnabled(OkxProperties base) {
        OkxProperties.Strategy s = base.strategy();
        OkxProperties.Strategy.Trading t = s.trading();
        OkxProperties.Strategy.Trading enabled = new OkxProperties.Strategy.Trading(true, t.mode(), t.apiKey(),
                t.secretKey(), t.passphrase(), t.feeTaker(), t.feeMaker(), t.slippageBps(), t.maxPositions(),
                t.maxShadowPositions(), t.capitalPerCoinUsd(), t.maxDailyNotionalUsd(), t.minLotSizing(),
                t.dailyBatch());
        OkxProperties.Strategy strategy = new OkxProperties.Strategy(s.enabled(), s.shadow(), s.health(),
                s.backtest(), enabled, s.screener());
        return new OkxProperties(base.baseUrl(), base.connectTimeoutMs(), base.readTimeoutMs(), base.userAgent(),
                base.retry(), base.rateLimit(), base.backfill(), base.sync(), base.schedule(), base.apiLog(),
                base.db(), strategy);
    }

    private static JsonNode position(String liqPx, double notional) {
        return MAPPER.readTree("{\"instId\":\"" + INST + "\",\"pos\":\"10\",\"posSide\":\"long\""
                + ",\"avgPx\":\"100\",\"markPx\":\"100\",\"liqPx\":\"" + liqPx + "\""
                + ",\"notionalUsd\":\"" + notional + "\",\"lever\":\"5\",\"mgnMode\":\"isolated\""
                + ",\"upl\":\"-1.5\",\"margin\":\"200\"}");
    }

    private static HealthStateRow state(String rule, String level) {
        return new HealthStateRow(HealthObjectKind.COIN, INST, rule, level, level, 6, 0,
                OffsetDateTime.parse("2026-11-29T03:00:00Z"), null, null, null, null, null);
    }

    private static DcaBotRow bot(String instId, String side) {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-29T03:00:00Z");
        return new DcaBotRow(ALGO, instId, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, side,
                DcaBotRow.STATE_RUNNING, now, "{\"pxSteps\":\"0.01\"}", 1, 100d, 500d, 7,
                1_700_000_000_000L, now, now, null, null, DcaBotRow.SOURCE_CREATE);
    }

    @Test
    @DisplayName("清单带出体检结论，按严重程度倒序")
    void suggestionsCarryHealthLevel() {
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("50", 500d)));
        List<HealthStateRow> rows = List.of(state("POS_STOP_PROXIMITY", "WARN"),
                state("POS_LIQ_PROXIMITY", "CRITICAL"));
        given(stateRepository.findByKind(HealthObjectKind.COIN)).willReturn(rows);
        given(stateRepository.forObject(HealthObjectKind.COIN, INST)).willReturn(rows);

        List<PositionDisposalService.Suggestion> list = service().suggestions();

        assertThat(list).hasSize(1);
        PositionDisposalService.Suggestion s = list.get(0);
        assertThat(s.instId()).isEqualTo(INST);
        assertThat(s.level()).isEqualTo("CRITICAL");
        assertThat(s.rules()).containsExactly("POS_LIQ_PROXIMITY", "POS_STOP_PROXIMITY");
        assertThat(s.executable()).isTrue();
        assertThat(s.position().distToLiqPct()).isEqualTo(50d);
    }

    @Test
    @DisplayName("距强平低于 2×mmr×杠杆时拒绝执行，且 force 绕不过")
    void nearLiquidationIsNeverExecutable() {
        // mark 100 / liq 96.5 → 3.5%；底线 = 2 × 0.005 × 5 = 5%。
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("96.5", 500d)));

        assertThatThrownBy(() -> service().dispose(INST, null, PositionDisposalService.CONFIRM_CLOSE, true, null, null))
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("距强平");
        verify(tradeClient, never()).closePosition(anyMap());
    }

    @Test
    @DisplayName("没有确认口令一律不执行")
    void needsConfirmPhrase() {
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("50", 500d)));

        assertThatThrownBy(() -> service().dispose(INST, null, "yes", false, null, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(PositionDisposalService.CONFIRM_CLOSE);
        verify(tradeClient, never()).closePosition(anyMap());
    }

    @Test
    @DisplayName("确认后真的调 close-position，并写一条 CLOSE_ALL 动作流水")
    void disposeSendsCloseAndLogs() {
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("50", 500d)));
        given(tradeClient.closePosition(anyMap())).willReturn(List.of(MAPPER.readTree("{\"sCode\":\"0\"}")));

        Map<String, Object> out = service().dispose(INST, null, PositionDisposalService.CONFIRM_CLOSE, false,
                "alice", "手动止损");

        assertThat(out).containsEntry("instId", INST);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> body = ArgumentCaptor.forClass(Map.class);
        verify(tradeClient).closePosition(body.capture());
        assertThat(body.getValue()).containsEntry("instId", INST).containsEntry("autoCxl", Boolean.FALSE);
        // 净持仓模式下不能带 posSide，否则上游直接拒绝。
        assertThat(body.getValue()).doesNotContainKey("posSide");
        verify(actionLog).insert(eq(HealthObjectKind.COIN), eq(INST), anyString(), eq(HealthAction.CLOSE_ALL),
                anyString(), anyMap(), eq("alice"));
    }

    @Test
    @DisplayName("机器人名下的仓不平，改为让调用方去停机器人")
    void botOwnedPositionIsRefused() {
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("50", 500d)));
        given(dcaBotRepository.liveBots()).willReturn(List.of(bot(INST, "long")));

        PositionDisposalService.Suggestion s = service().suggestions().get(0);

        assertThat(s.executable()).isFalse();
        assertThat(s.blockedReason()).contains(ALGO).contains("/stop");
        assertThatThrownBy(() -> service().dispose(INST, null, PositionDisposalService.CONFIRM_CLOSE, true, null, null))
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("马丁机器人");
    }

    @Test
    @DisplayName("点差异常时默认拦下，force=true 才放行")
    void thinBookBlocksUnlessForced() {
        given(tradeClient.positions("SWAP")).willReturn(List.of(position("50", 500d)));
        given(coinProfileService.currentSpreadBps(INST)).willReturn(40d);
        given(coinProfileService.latest(INST)).willReturn(Optional.of(profile(3d, 11d)));

        assertThatThrownBy(() -> service().dispose(INST, null, PositionDisposalService.CONFIRM_CLOSE, false, null, null))
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("点差");

        given(tradeClient.closePosition(anyMap())).willReturn(List.of(MAPPER.readTree("{\"sCode\":\"0\"}")));
        service().dispose(INST, null, PositionDisposalService.CONFIRM_CLOSE, true, null, null);
        verify(tradeClient).closePosition(anyMap());
    }

    @Test
    @DisplayName("停机器人要确认口令，停成功立刻关本地账")
    void stopBotClosesLedger() {
        given(dcaBotRepository.find(ALGO)).willReturn(bot(INST, "long"));
        given(tradeClient.stopDcaBot(anyMap())).willReturn(List.of(MAPPER.readTree("{\"sCode\":\"0\"}")));

        assertThatThrownBy(() -> service().stopBot(ALGO, "stop", null, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(PositionDisposalService.CONFIRM_STOP_BOT);
        verify(tradeClient, never()).stopDcaBot(anyMap());

        Map<String, Object> out = service().stopBot(ALGO, PositionDisposalService.CONFIRM_STOP_BOT, "alice", null);

        assertThat(out).containsEntry("algoId", ALGO).containsEntry("instId", INST);
        verify(tradeClient).stopDcaBot(anyMap());
        verify(dcaBotRepository).markClosed(eq(ALGO), anyString(), any(OffsetDateTime.class));
    }

    @Test
    @DisplayName("读不到交易所持仓时报错，而不是返回空清单")
    void readFailureIsNotAnEmptyList() {
        given(tradeClient.positions("SWAP")).willThrow(new IllegalStateException("boom"));

        assertThatThrownBy(() -> service().suggestions())
                .isInstanceOf(UnprocessableException.class)
                .hasMessageContaining("读取交易所持仓失败");
    }

    /** 只关心点差两个字段的最小画像；其余列留空（处置通道不读它们）。 */
    private static CoinProfile profile(double spreadMed, double spreadP99) {
        return new CoinProfile(INST, 1, OffsetDateTime.parse("2026-11-29T03:00:00Z"), null, null,
                1.0d, null, null, null, null, null, null, null, null, null,
                spreadMed, spreadP99, 50_000_000d, CoinProfile.TIER_A, 1.0d, null, null, null,
                null, null, null, null, 30, CoinProfile.SOURCE_SELF, false,
                0.001d, 0.1d, 1d, 5d, 50d, CoinProfile.QUALITY_GOOD, null);
    }
}