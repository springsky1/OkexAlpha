package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.health.CoinProfileService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 马丁机器人账本对账的口径测试。
 *
 * <p>这里守的是三条最容易被写坏的边界：① 官方接口抖动时一轮对账不能把账本清空；
 * ② 机器人从官方列表消失必须「先告警、后关账」，不能第一次没看到就判死；
 * ③ 对账只更新 state 与心跳，绝不覆盖建仓参数快照。</p>
 */
class DcaBotServiceTest {

    private static final String INST = "BTC-USDT-SWAP";
    private static final String ALGO = "4124804902344380416";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MartingaleBotService botService;
    private DcaBotRepository repository;
    private CoinProfileService coinProfileService;
    private OkxProperties properties;
    private MutableClock clock;

    /** 可推进的假时钟：对账的「连续消失多久」必须能被测试直接驱动。 */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-11-29T03:00:00Z");

        void advance(long ms) {
            now = now.plusMillis(ms);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @BeforeEach
    void setUp() {
        botService = mock(MartingaleBotService.class);
        repository = mock(DcaBotRepository.class);
        coinProfileService = mock(CoinProfileService.class);
        properties = OkxProperties.defaults();
        clock = new MutableClock();
    }

    private DcaBotService service() {
        return new DcaBotService(botService, repository, coinProfileService, properties, MAPPER, clock);
    }

    private static DcaBotRow bot(String algoId, String instId) {
        OffsetDateTime now = OffsetDateTime.parse("2026-11-29T03:00:00Z");
        return new DcaBotRow(algoId, instId, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, "long",
                DcaBotRow.STATE_RUNNING, now, "{\"pxSteps\":\"0.01\"}", 1, 100d, 500d, 7, 1_700_000_000_000L,
                now, now, null, null, DcaBotRow.SOURCE_CREATE);
    }

    private static JsonNode node(String algoId, String instId, String state) {
        return MAPPER.readTree("{\"algoId\":\"" + algoId + "\",\"instId\":\"" + instId
                + "\",\"state\":\"" + state + "\",\"direction\":\"long\",\"createTime\":\"1700000000000\"}");
    }

    /** 官方 ongoing-list 里的一整行（数字全是字符串，与真实响应一致）。 */
    private static JsonNode fullNode(String algoId, String instId) {
        return MAPPER.readTree("{\"algoId\":\"" + algoId + "\",\"instId\":\"" + instId + "\""
                + ",\"algoOrdType\":\"contract_dca\",\"state\":\"running\",\"direction\":\"long\""
                + ",\"lever\":\"5\",\"initOrdAmt\":\"20\",\"safetyOrdAmt\":\"20\""
                + ",\"maxSafetyOrds\":\"4\",\"pxSteps\":\"0.01\",\"pxStepsMult\":\"1\""
                + ",\"volMult\":\"1.5\",\"tpPriceRange\":\"0.021\",\"slPct\":\"0.1\""
                + ",\"slMode\":\"market\",\"ctVal\":\"0.01\",\"investmentAmt\":\"50\""
                + ",\"tradeQuoteCcy\":\"USDT\",\"createTime\":\"1700000000000\"}");
    }

    @Test
    @DisplayName("补登 DISCOVERED 时从官方 ongoing 抽出建仓参数，而不是写空快照")
    void discoveredBotKeepsOngoingSnapshot() {
        given(botService.ongoing(anyString())).willReturn(List.of(fullNode("999", INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(0);
        given(repository.liveBots()).willReturn(List.of());

        service().reconcile();

        ArgumentCaptor<String> snapshot = ArgumentCaptor.forClass(String.class);
        verify(repository).upsertDiscovered(eq("999"), eq(INST), eq(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA),
                eq("long"), eq("running"), snapshot.capture(), eq(1_700_000_000_000L), any());
        // lever -> leverage：键名必须跟建仓时写的一致，HealthPlanMath 才认。
        assertThat(snapshot.getValue()).contains("\"leverage\":\"5\"").contains("\"initOrdAmt\":\"20\"")
                .contains("\"maxSafetyOrds\":\"4\"").contains("\"pxSteps\":\"0.01\"")
                .contains("\"snapshotSource\":\"ONGOING\"");
        // 官方回传的 tpPriceRange 是价格不是比例；当成 tpPct 写进快照会让 DCA_TP_FIT 永远判安全。
        assertThat(snapshot.getValue()).contains("\"tpPrice\":\"0.021\"").doesNotContain("\"tpPct\"");
    }

    @Test
    @DisplayName("official 行里没有杠杆或首单金额时不猜参数，保持空快照")
    void discoveredBotWithoutPlanFieldsKeepsEmptySnapshot() {
        given(botService.ongoing(anyString())).willReturn(List.of(node("999", INST, "running")));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(0);
        given(repository.liveBots()).willReturn(List.of());

        service().reconcile();

        verify(repository).upsertDiscovered(eq("999"), eq(INST), eq(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA),
                eq("long"), eq("running"), eq("{}"), any(), any());
    }

    @Test
    @DisplayName("历史机器人快照为空时，本轮对账顺手回填一次")
    void existingEmptySnapshotIsBackfilled() {
        DcaBotRow empty = new DcaBotRow(ALGO, INST, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, "long",
                DcaBotRow.STATE_RUNNING, OffsetDateTime.parse("2026-11-29T03:00:00Z"), "{}", 1, null, null, null,
                1_700_000_000_000L, OffsetDateTime.parse("2026-11-29T03:00:00Z"),
                OffsetDateTime.parse("2026-11-29T03:00:00Z"), null, null, DcaBotRow.SOURCE_DISCOVERED);
        given(botService.ongoing(anyString())).willReturn(List.of(fullNode(ALGO, INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(1);
        given(repository.find(ALGO)).willReturn(empty);
        given(repository.liveBots()).willReturn(List.of(empty));
        given(repository.bumpParams(anyString(), anyString())).willReturn(1);

        service().reconcile();

        ArgumentCaptor<String> snapshot = ArgumentCaptor.forClass(String.class);
        verify(repository).bumpParams(eq(ALGO), snapshot.capture());
        assertThat(snapshot.getValue()).contains("\"leverage\":\"5\"");
    }

    /** 生产 18080 实测的一整行（AR-USDT-SWAP，字段与官方响应一字不差）。 */
    private static JsonNode realArRow() {
        return MAPPER.readTree("{\"algoClOrdId\":\"\",\"algoId\":\"4129661658878853120\""
                + ",\"algoOrdType\":\"contract_dca\",\"cTime\":\"1795575908127\""
                + ",\"ctVal\":\"0.1000\",\"direction\":\"short\",\"initOrdAmt\":\"2\""
                + ",\"instId\":\"AR-USDT-SWAP\",\"investmentAmt\":\"9.5\",\"lever\":\"1\""
                + ",\"maxSafetyOrds\":\"2\",\"pxSteps\":\"0.05\",\"pxStepsMult\":\"1\""
                + ",\"safetyOrdAmt\":\"3\",\"slMode\":\"market\",\"slPct\":\"0.2\""
                + ",\"state\":\"running\",\"tpPriceRange\":\"2.116631\",\"volMult\":\"1.5\"}");
    }

    @Test
    @DisplayName("真实官方行能抽出完整快照，止盈按价格口径保存")
    void realOngoingRowProducesCompleteSnapshot() {
        String snapshot = service().snapshotFromOngoing(realArRow());

        assertThat(snapshot).contains("\"leverage\":\"1\"").contains("\"initOrdAmt\":\"2\"")
                .contains("\"safetyOrdAmt\":\"3\"").contains("\"maxSafetyOrds\":\"2\"")
                .contains("\"pxSteps\":\"0.05\"").contains("\"volMult\":\"1.5\"")
                .contains("\"slPct\":\"0.2\"").contains("\"ctVal\":\"0.1000\"")
                .contains("\"tpPrice\":\"2.116631\"").doesNotContain("\"tpPct\"");
        assertThat(DcaBotService.createdAtMs(realArRow())).isEqualTo(1_795_575_908_127L);
    }

    @Test
    @DisplayName("官方 ongoing 只带 cTime 时也能落建仓时刻")
    void discoveredBotUsesCTimeAsCreatedAt() {
        given(botService.ongoing(anyString())).willReturn(List.of(fullNode("999", INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(0);
        given(repository.liveBots()).willReturn(List.of());

        service().reconcile();

        verify(repository).upsertDiscovered(eq("999"), eq(INST), eq(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA),
                eq("long"), eq("running"), anyString(), eq(1_700_000_000_000L), any());
    }

    @Test
    @DisplayName("ONGOING 快照缺止盈时只补 tpPrice，不动其它参数")
    void ongoingSnapshotWithoutTpGetsTpPriceMerged() {
        DcaBotRow legacy = new DcaBotRow(ALGO, INST, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, "long",
                DcaBotRow.STATE_RUNNING, OffsetDateTime.parse("2026-11-29T03:00:00Z"),
                "{\"leverage\":\"5\",\"pxSteps\":\"0.01\",\"snapshotSource\":\"ONGOING\"}", 1, 100d,
                500d, 7, 1_700_000_000_000L, OffsetDateTime.parse("2026-11-29T03:00:00Z"),
                OffsetDateTime.parse("2026-11-29T03:00:00Z"), null, null, DcaBotRow.SOURCE_DISCOVERED);
        given(botService.ongoing(anyString())).willReturn(List.of(fullNode(ALGO, INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(1);
        given(repository.find(ALGO)).willReturn(legacy);
        given(repository.liveBots()).willReturn(List.of(legacy));
        given(repository.bumpParams(anyString(), anyString())).willReturn(1);

        service().reconcile();

        ArgumentCaptor<String> snapshot = ArgumentCaptor.forClass(String.class);
        verify(repository).bumpParams(eq(ALGO), snapshot.capture());
        // 只补止盈价：层距等权威字段保持原样。
        assertThat(snapshot.getValue()).contains("\"tpPrice\":\"0.021\"")
                .contains("\"pxSteps\":\"0.01\"").contains("\"tpPriceSource\":\"ONGOING\"");
    }

    @Test
    @DisplayName("已有权威快照（建仓时记的）绝不被 ongoing 回读覆盖")
    void existingCreateSnapshotIsNotOverwritten() {
        given(botService.ongoing(anyString())).willReturn(List.of(fullNode(ALGO, INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(1);
        given(repository.find(ALGO)).willReturn(bot(ALGO, INST));
        given(repository.liveBots()).willReturn(List.of(bot(ALGO, INST)));

        service().reconcile();

        verify(repository, never()).bumpParams(anyString(), anyString());
    }

    @Test
    @DisplayName("官方接口不可用时本轮跳过，绝不把本地账本判死")
    void skippedWhenOngoingFetchFails() {
        given(botService.ongoing(anyString())).willThrow(new RuntimeException("okx down"));

        DcaBotService.ReconcileResult result = service().reconcile();

        assertThat(result.skipped()).isTrue();
        assertThat(result.vanished()).isEmpty();
        verify(repository, never()).markClosed(anyString(), anyString(), any());
        verify(repository, never()).liveBots();
    }

    @Test
    @DisplayName("首次缺失只登记为疑似消失，不到宽限期绝不关账")
    void firstMissingIsNotClosed() {
        given(botService.ongoing(anyString())).willReturn(List.of(node(ALGO + "X", INST, "running")));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(1);
        given(repository.liveBots()).willReturn(List.of(bot(ALGO, INST)));

        DcaBotService service = service();
        DcaBotService.ReconcileResult result = service.reconcile();

        assertThat(result.vanished()).containsExactly(ALGO);
        assertThat(result.closed()).isZero();
        verify(repository, never()).markClosed(anyString(), anyString(), any());
        assertThat(service.vanishedBeyondAlert(ALGO)).isFalse();
    }

    @Test
    @DisplayName("缺失满 15 分钟进入告警态，此时仍未关账")
    void vanishedBeyondAlertButNotClosed() {
        given(botService.ongoing(anyString())).willReturn(List.of());
        given(repository.liveBots()).willReturn(List.of(bot(ALGO, INST)));

        DcaBotService service = service();
        service.reconcile();
        clock.advance(DcaBotService.VANISH_ALERT_MS);

        assertThat(service.vanishedBeyondAlert(ALGO)).isTrue();
        assertThat(service.vanishedBeyondAlertIds()).contains(ALGO);
        verify(repository, never()).markClosed(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("连续缺失满宽限期才关账，并把原因写进 stopReason")
    void closedAfterGracePeriod() {
        given(botService.ongoing(anyString())).willReturn(List.of());
        given(repository.liveBots()).willReturn(List.of(bot(ALGO, INST)));

        DcaBotService service = service();
        service.reconcile();
        clock.advance(DcaBotService.CLOSE_GRACE_MS);
        DcaBotService.ReconcileResult result = service.reconcile();

        assertThat(result.closed()).isEqualTo(1);
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(repository).markClosed(eq(ALGO), reason.capture(), any());
        assertThat(reason.getValue()).isEqualTo("MISSING_IN_ONGOING");
        // 关账后不再算「疑似消失」，否则 DCA_VANISHED 会一直对着一条已关账的记录报警。
        assertThat(service.vanishedBeyondAlertIds()).isEmpty();
    }

    @Test
    @DisplayName("重新出现在官方列表里立刻清掉疑似消失标记")
    void reappearingBotClearsMissingFlag() {
        given(botService.ongoing(anyString()))
                .willReturn(List.of())
                .willReturn(List.of(node(ALGO, INST, "running")));
        given(repository.liveBots()).willReturn(List.of(bot(ALGO, INST)));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(1);

        DcaBotService service = service();
        service.reconcile();
        clock.advance(DcaBotService.VANISH_ALERT_MS);
        assertThat(service.vanishedBeyondAlert(ALGO)).isTrue();

        service.reconcile();
        assertThat(service.missingSince()).doesNotContainKey(ALGO);
    }

    @Test
    @DisplayName("官方有本地无时补登为 DISCOVERED，不覆盖已有记录")
    void unknownBotIsDiscovered() {
        given(botService.ongoing(anyString())).willReturn(List.of(node("999", INST, "running")));
        given(repository.touch(anyString(), anyString(), any(), any())).willReturn(0);
        given(repository.liveBots()).willReturn(List.of());

        DcaBotService.ReconcileResult result = service().reconcile();

        assertThat(result.discovered()).isEqualTo(1);
        verify(repository).upsertDiscovered(eq("999"), eq(INST), eq(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA),
                eq("long"), eq("running"), eq("{}"), eq(1_700_000_000_000L), any());
        verify(repository, never()).upsertCreate(any());
    }

    @Test
    @DisplayName("建仓登记写入参数快照、方向与当时的画像版本")
    void registerCreateStoresSnapshotAndProfileVersion() {
        CoinProfile profile = mock(CoinProfile.class);
        given(profile.profileVersion()).willReturn(7);
        given(coinProfileService.latest(INST)).willReturn(Optional.of(profile));
        Map<String, Object> createResult = new LinkedHashMap<>();
        createResult.put("algoId", ALGO);
        createResult.put("params", Map.of("direction", "long", "pxSteps", "0.01"));
        createResult.put("investmentUsd", 100d);
        createResult.put("notionalUsd", 500d);

        service().registerCreate(INST, ALGO, createResult, 1_700_000_000_000L);

        ArgumentCaptor<DcaBotRow> captor = ArgumentCaptor.forClass(DcaBotRow.class);
        verify(repository).upsertCreate(captor.capture());
        DcaBotRow saved = captor.getValue();
        assertThat(saved.algoId()).isEqualTo(ALGO);
        assertThat(saved.instId()).isEqualTo(INST);
        assertThat(saved.side()).isEqualTo("long");
        assertThat(saved.state()).isEqualTo(DcaBotRow.STATE_RUNNING);
        assertThat(saved.paramsSnapshot()).contains("0.01");
        assertThat(saved.paramsVersion()).isEqualTo(1);
        assertThat(saved.profileVersionAtCreate()).isEqualTo(7);
        assertThat(saved.investmentUsd()).isEqualTo(100d);
        assertThat(saved.notionalUsd()).isEqualTo(500d);
        assertThat(saved.source()).isEqualTo(DcaBotRow.SOURCE_CREATE);
        assertThat(saved.closedAt()).isNull();
    }

    @Test
    @DisplayName("创建成功但本地登记失败不影响返回（机器人已在交易所建好）")
    void ledgerFailureDoesNotBreakCreate() {
        given(botService.create(INST, null, null)).willReturn(Map.of("algoId", ALGO, "params", Map.of()));
        given(coinProfileService.latest(INST)).willReturn(Optional.empty());
        // upsertCreate 返回 void，不能用 given(...) 打桩，必须走 doThrow().when()。
        org.mockito.Mockito.doThrow(new RuntimeException("db down")).when(repository).upsertCreate(any());

        Map<String, Object> out = service().create(INST, null, null);

        assertThat(out.get("algoId")).isEqualTo(ALGO);
    }

    @Test
    @DisplayName("响应里没有 algoId 时不登记（无法做主键）")
    void createWithoutAlgoIdSkipsRegistration() {
        given(botService.create(INST, null, null)).willReturn(Map.of("params", Map.of()));

        service().create(INST, null, null);

        verify(repository, never()).upsertCreate(any());
    }

    @Test
    @DisplayName("定时对账在策略开关关闭时整体不跑")
    void scheduledReconcileSkippedWhenStrategyDisabled() {
        OkxProperties disabled = new OkxProperties(properties.baseUrl(), properties.connectTimeoutMs(),
                properties.readTimeoutMs(), properties.userAgent(), properties.retry(), properties.rateLimit(),
                properties.backfill(), properties.sync(), properties.schedule(), properties.apiLog(), properties.db(),
                new OkxProperties.Strategy(false, properties.strategy().shadow(), properties.strategy().health(),
                        properties.strategy().backtest(), properties.strategy().trading(),
                        properties.strategy().screener()));
        new DcaBotService(botService, repository, coinProfileService, disabled, MAPPER, clock).scheduledReconcile();

        verify(botService, never()).ongoing(anyString());
    }
}