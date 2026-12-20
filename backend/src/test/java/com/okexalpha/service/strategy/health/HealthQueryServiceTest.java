package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.HealthVerdictRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.HealthVerdictRepository.AccuracyCounts;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.DataQuality;
import com.okexalpha.strategy.health.HealthAction;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthRules;

import tools.jackson.databind.ObjectMapper;

/**
 * 只读视图的验收。这里钉住的是「页面能不能信」的三件事：
 * 规则名与维度必须来自元数据而不是对象行、非 CRITICAL 不许给出处置动作、
 * 以及没有画像时必须明说「阈值缺失」而不是悄悄按 OK 展示。
 */
class HealthQueryServiceTest {

    private static final long NOW = 1_700_000_000_000L;

    private HealthStateRepository stateRepository;
    private HealthVerdictRepository verdictRepository;
    private DcaBotRepository dcaBotRepository;
    private CoinProfileService coinProfileService;
    private HealthRunService healthRunService;
    private HealthQueryService service;

    @BeforeEach
    void setUp() {
        stateRepository = mock(HealthStateRepository.class);
        verdictRepository = mock(HealthVerdictRepository.class);
        dcaBotRepository = mock(DcaBotRepository.class);
        coinProfileService = mock(CoinProfileService.class);
        healthRunService = mock(HealthRunService.class);
        service = new HealthQueryService(stateRepository, verdictRepository, dcaBotRepository,
                coinProfileService, healthRunService, new ObjectMapper(), 90_000L);
    }

    private static HealthStateRow state(String rule, String level, String metricJson) {
        return new HealthStateRow(HealthObjectKind.COIN, "BTC-USDT-SWAP", rule, level, HealthLevel.OK, 6, 0,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"), null, null, null, metricJson, null);
    }

    private static CoinProfile profile(String source) {
        return new CoinProfile("BTC-USDT-SWAP", 2, OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                NOW - 86_400_000L, NOW, 0.45d, 0.5d, 0.02d, 3, 1.0d, CoinProfile.VOL_NORMAL, 0.3d, 0.5d,
                5.0d, 3_600_000L, 5d, 20d, 100_000_000d, CoinProfile.TIER_A, 1.0d, 1.0d, 1.0d, 5.0d,
                null, null, 1.0d, 0.5d, 60, source, false, 0.01d, 0.1d, 1d, 1d, 100d,
                CoinProfile.QUALITY_GOOD, "{}");
    }

    @Test
    @DisplayName("规则标题与维度取自元数据；只有 CRITICAL 才给处置动作")
    void ruleViewsUseMetadataAndOnlyActOnCritical() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state(HealthRules.POS_LIQ_PROXIMITY, HealthLevel.CRITICAL, "{}"),
                        state(HealthRules.POS_HOLD_TIMEOUT, HealthLevel.WARN, "{}")));
        given(coinProfileService.latest("BTC-USDT-SWAP")).willReturn(Optional.of(profile(CoinProfile.SOURCE_SELF)));

        HealthQueryService.ObjectView view = service.coin("BTC-USDT-SWAP");

        assertThat(view.worstLevel()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(view.rules()).hasSize(2);
        HealthQueryService.RuleView critical = view.rules().get(0);
        assertThat(critical.rule()).isEqualTo(HealthRules.POS_LIQ_PROXIMITY);
        assertThat(critical.title()).isEqualTo(HealthRules.find(HealthRules.POS_LIQ_PROXIMITY).title());
        assertThat(critical.tag()).isEqualTo(HealthRules.find(HealthRules.POS_LIQ_PROXIMITY).tag());
        assertThat(critical.blocking()).isTrue();
        /* CRITICAL 才给处置动作，且动作取自规则元数据（POS_LIQ_PROXIMITY 默认 REDUCE_HALF） */
        assertThat(critical.nextAction()).isEqualTo(HealthRules.find(HealthRules.POS_LIQ_PROXIMITY).defaultAction());
        /* WARN 不算「可处置」，一律只通知 */
        assertThat(view.rules().get(1).nextAction()).isEqualTo(HealthAction.NOTIFY);
    }

    @Test
    @DisplayName("维度标签去重，且只统计到 WATCH 及以上")
    void tagsAreDedupedAndActionableOnly() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state(HealthRules.POS_LIQ_PROXIMITY, HealthLevel.CRITICAL, "{}"),
                        state(HealthRules.POS_STOP_PROXIMITY, HealthLevel.WARN, "{}"),
                        state(HealthRules.POS_HOLD_TIMEOUT, HealthLevel.OK, "{}")));
        given(coinProfileService.latest(anyString())).willReturn(Optional.empty());

        HealthQueryService.ObjectView view = service.coin("BTC-USDT-SWAP");

        assertThat(view.tags()).containsExactly("MARGIN");
    }

    @Test
    @DisplayName("没有画像时明说阈值缺失，不假装正常")
    void missingProfileIsCalledOut() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP")).willReturn(List.of());
        given(coinProfileService.latest("BTC-USDT-SWAP")).willReturn(Optional.empty());

        HealthQueryService.ObjectView view = service.coin("BTC-USDT-SWAP");

        assertThat(view.worstLevel()).isEqualTo(HealthLevel.OK);
        assertThat(view.profile()).isNull();
        assertThat(view.note()).contains("还没有画像");
    }

    @Test
    @DisplayName("阈值退化为兜底时必须写明来源")
    void degradedThresholdIsDisclosed() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP")).willReturn(List.of());
        given(coinProfileService.latest("BTC-USDT-SWAP"))
                .willReturn(Optional.of(profile(CoinProfile.SOURCE_PEER)));

        HealthQueryService.ObjectView view = service.coin("BTC-USDT-SWAP");

        assertThat(view.note()).contains(CoinProfile.SOURCE_PEER);
        assertThat(view.profile()).containsEntry("thresholdSource", CoinProfile.SOURCE_PEER);
    }

    @Test
    @DisplayName("本地没有登记的机器人要提示「需先对账」，而不是显示成健康")
    void unknownBotIsFlagged() {
        given(dcaBotRepository.find("algo-x")).willReturn(null);
        given(stateRepository.forObject(HealthObjectKind.BOT, "algo-x")).willReturn(List.of());

        HealthQueryService.ObjectView view = service.bot("algo-x");

        assertThat(view.bot()).isNull();
        assertThat(view.note()).contains("对账");
    }

    @Test
    @DisplayName("机器人视图带 params 快照与运行态")
    void botViewCarriesParams() {
        DcaBotRow row = new DcaBotRow("algo-1", "BTC-USDT-SWAP", "contract_dca", "long",
                DcaBotRow.STATE_RUNNING, OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                "{\"lever\":5}", 3, 100d, 500d, 2, NOW, OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                OffsetDateTime.parse("2026-01-01T00:00:00Z"), null, null, DcaBotRow.SOURCE_CREATE);
        given(dcaBotRepository.find("algo-1")).willReturn(row);
        given(stateRepository.forObject(HealthObjectKind.BOT, "algo-1")).willReturn(List.of());
        given(coinProfileService.latest("BTC-USDT-SWAP")).willReturn(Optional.empty());

        HealthQueryService.ObjectView view = service.bot("algo-1");

        assertThat(view.bot()).containsEntry("instId", "BTC-USDT-SWAP")
                .containsEntry("paramsVersion", 3)
                .containsEntry("live", true)
                .containsEntry("holdsPosition", true);
        assertThat(view.bot().get("params")).isNotNull();
    }

    @Test
    @DisplayName("verdicts 的 limit 被夹到 1..500，避免一次拉空整张表")
    void verdictsClampLimit() {
        given(verdictRepository.recentByRule("POS_LIQ_PROXIMITY", 500)).willReturn(List.of());

        service.verdicts(null, null, "POS_LIQ_PROXIMITY", 100_000);

        verify(verdictRepository).recentByRule("POS_LIQ_PROXIMITY", 500);
    }

    @Test
    @DisplayName("无过滤的判定流水取最近记录，而不是回填任务的待办队列")
    void verdictsWithoutFilterUseRecentAll() {
        given(verdictRepository.recentAll(500)).willReturn(List.of());

        service.verdicts(null, null, null, 100_000);

        verify(verdictRepository).recentAll(500);
        verify(verdictRepository, org.mockito.Mockito.never()).pendingOutcome(anyInt());
    }

    @Test
    @DisplayName("accuracy 在分母为 0 时给 null，不写 0% 误导成「全错」")
    void accuracyWithoutSamplesIsNull() {
        List<Map<String, Object>> rows = service.accuracy(30);

        assertThat(rows).hasSize(HealthRules.all().size());
        assertThat(rows.get(0)).containsEntry("accuracy", null);
        assertThat(rows.get(0)).containsEntry("validHitRate", null).containsEntry("validTotal", 0L);
    }

    @Test
    @DisplayName("旧 accuracy 保留所有已回填结果，新 validHitRate 只计 HIT 和 MISS")
    void accuracyComputesRatio() {
        given(verdictRepository.accuracyByRule(7)).willReturn(Map.of(
                HealthRules.POS_LIQ_PROXIMITY, new AccuracyCounts(3, 4, 0, 1, 0, 0)));

        List<Map<String, Object>> rows = service.accuracy(7);

        Map<String, Object> first = rows.get(0);
        assertThat(first).containsEntry("hits", 3L).containsEntry("total", 4L)
                .containsEntry("accuracy", 0.75d).containsEntry("validHitRate", 1d);
    }

    @Test
    void accuracyClampsWindowToOneThrough365Days() {
        service.accuracy(0);
        service.accuracy(366);

        verify(verdictRepository).accuracyByRule(1);
        verify(verdictRepository).accuracyByRule(365);
    }

    @Test
    @DisplayName("rules 目录覆盖全部规则，且每条都带前端需要的字段")
    void ruleCatalogComplete() {
        List<Map<String, Object>> rows = service.ruleCatalog();

        assertThat(rows).hasSize(HealthRules.all().size());
        for (Map<String, Object> row : rows) {
            assertThat(row).containsKeys("id", "objectKind", "tag", "title", "description",
                    "defaultAction", "blocking", "immediate");
        }
    }

    @Test
    @DisplayName("system 同时给出组合层与系统层，并带最近一轮时间")
    void systemHasBothLayers() {
        given(healthRunService.lastRunAtMs()).willReturn(NOW);

        long before = System.currentTimeMillis();
        Map<String, Object> body = service.system();

        assertThat(body).containsKeys("portfolio", "system", "lastRunAtMs");
        assertThat(body).containsEntry("lastRunAtMs", NOW);
        assertThat(body.get("objects")).isEqualTo(List.of(body.get("portfolio"), body.get("system")));
        assertThat(body).containsEntry("intervalMs", 90_000L);
        assertThat((Long) body.get("serverTimeMs")).isBetween(before, System.currentTimeMillis());
    }

    @Test
    @DisplayName("system 只展示最近一轮体检的组合对象，不返回旧轮次残留的影子敞口")
    void systemOnlyShowsLatestBatchPortfolioObjects() {
        OffsetDateTime latest = OffsetDateTime.parse("2026-12-17T18:04:47Z");
        OffsetDateTime stale = OffsetDateTime.parse("2026-12-17T12:31:51Z");
        given(stateRepository.findByKind("PORTFOLIO")).willReturn(List.of(
                new HealthStateRow("PORTFOLIO", "ACCOUNT", HealthRules.ACCOUNT_DRAWDOWN, HealthLevel.OK,
                        HealthLevel.OK, 0, 0, latest, null, null, null, "{}", null),
                new HealthStateRow("PORTFOLIO", "L1", HealthRules.CLUSTER_EXPOSURE, HealthLevel.OK,
                        HealthLevel.OK, 0, 0, latest, null, null, null, "{}", null),
                new HealthStateRow("PORTFOLIO", "CAP-USDT-SWAP", HealthRules.COIN_EXPOSURE, HealthLevel.WATCH,
                        HealthLevel.WATCH, 870, 0, stale, null, null, null, "{}", null)));

        Map<String, Object> body = service.system();

        @SuppressWarnings("unchecked")
        List<HealthQueryService.ObjectView> objects = (List<HealthQueryService.ObjectView>) body.get("objects");
        assertThat(objects).extracting(v -> v.objectKind() + ":" + v.objectId())
                .contains("PORTFOLIO:ACCOUNT", "PORTFOLIO:L1")
                .doesNotContain("PORTFOLIO:CAP-USDT-SWAP");
    }
}
