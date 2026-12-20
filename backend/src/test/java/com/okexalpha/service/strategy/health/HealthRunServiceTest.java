package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.KlineRow;
import com.okexalpha.domain.KlineType;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.repository.FundingRateRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.live.RealAccountSource;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.service.sync.PositionTierService;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.DataQuality;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthRules;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 编排层的验收：重点不是「算得对」（那是规则单测的事），而是「闸门真的起作用」。
 *
 * <p>这里钉四件在生产里最容易悄悄失效、也最容易造成误杀的事：
 * <ol>
 *   <li>数据先行——拿不到价格时只能 UNKNOWN，绝不能按 0 价算出「已爆仓」；</li>
 *   <li>持续性确认——首轮 CRITICAL 必须被压到 WATCH，连撞三轮才升 WARN；</li>
 *   <li>例外通道——immediate 规则（止损在强平之后）不许被任何闸门削弱；</li>
 *   <li>失败隔离——某一层的采集炸了，不能清空上一轮结论，也不能伪装成全绿。</li>
 * </ol>
 */
class HealthRunServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String INST = "BTC-USDT-SWAP";
    private static final String ALGO = "algo-1";

    /** verdict 流水的一条（持久化断言只看这几个字段）。 */
    private record Saved(String kind, String id, String rule, String level, boolean blocking, String quality,
            String message, String metric) {
    }

    private ShadowRepository shadowRepository;
    private ShadowEngine shadowEngine;
    private MartingaleBotService martingaleBotService;
    private DcaBotService dcaBotService;
    private CoinProfileService coinProfileService;
    private HealthStateRepository stateRepository;
    private HealthVerdictRepository verdictRepository;
    private PositionTierService positionTierService;
    private KlineRepository klineRepository;
    private FundingRateRepository fundingRateRepository;
    private OkxApiClient okxApiClient;
    private OkxTradeClient tradeClient;
    private RealAccountSource realAccountSource;
    private HealthRunService service;
    private final List<Saved> saved = new ArrayList<>();

    @BeforeEach
    void setUp() {
        shadowRepository = mock(ShadowRepository.class);
        shadowEngine = mock(ShadowEngine.class);
        martingaleBotService = mock(MartingaleBotService.class);
        dcaBotService = mock(DcaBotService.class);
        coinProfileService = mock(CoinProfileService.class);
        stateRepository = mock(HealthStateRepository.class);
        verdictRepository = mock(HealthVerdictRepository.class);
        positionTierService = mock(PositionTierService.class);
        klineRepository = mock(KlineRepository.class);
        fundingRateRepository = mock(FundingRateRepository.class);
        okxApiClient = mock(OkxApiClient.class);
        tradeClient = mock(OkxTradeClient.class);
        realAccountSource = mock(RealAccountSource.class);
        saved.clear();

        given(shadowRepository.openPositions()).willReturn(List.of());
        given(shadowRepository.totalOpenMargin()).willReturn(0d);
        given(shadowRepository.countRunningBackfills()).willReturn(0L);
        given(shadowRepository.apiOutcomeCountsByGroup(anyInt())).willReturn(new long[] {0L, 0L, 0L, 0L});
        given(shadowRepository.portfolioEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(10_000d, 10_000d, 0d, nowMs()));
        given(shadowRepository.accountEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(10_000d, 10_000d, 0d, nowMs()));
        given(shadowRepository.latestPortfolio()).willReturn(portfolio(10_000d));
        given(shadowRepository.latestFundingRate(anyString())).willReturn(null);
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(false, 0d, 0d, 0, nowMs(), "unavailable"));
        given(dcaBotService.liveBots()).willReturn(List.of());
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of());
        given(coinProfileService.currentSpreadBps(anyString())).willReturn(null);
        given(klineRepository.maxTs(anyString(), anyString(), anyString())).willReturn(nowMs() - 30_000L);
        given(fundingRateRepository.query(anyString(), any(), any(), anyInt(), anyBoolean()))
                .willReturn(List.of());
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.empty());
        given(tradeClient.positions("SWAP")).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of());
        given(martingaleBotService.currentCycleSubOrders(anyString())).willReturn(List.of());
        given(shadowEngine.strategyParams()).willReturn(Map.of());
        given(shadowEngine.lastPrice(anyString())).willReturn(0d);
        given(shadowEngine.defaultParams()).willReturn(null);
        given(stateRepository.find(anyString(), anyString(), anyString())).willReturn(Optional.empty());
        given(verdictRepository.insert(any(), anyString(), anyString(), anyString(), anyString(), anyBoolean(),
                any(), any(), any(), any(), anyString(), anyString(), anyString()))
                .willAnswer(inv -> {
                    saved.add(new Saved(inv.getArgument(1), inv.getArgument(2), inv.getArgument(3),
                            inv.getArgument(4), inv.getArgument(5), inv.getArgument(10), inv.getArgument(11),
                            inv.getArgument(12)));
                    return 1L;
                });

        service = new HealthRunService(shadowRepository, shadowEngine, martingaleBotService, dcaBotService,
                coinProfileService, stateRepository, verdictRepository, positionTierService, klineRepository,
                fundingRateRepository, okxApiClient, tradeClient, realAccountSource, OkxProperties.defaults(),
                MAPPER);
    }

    // ------------------------------------------------------------------ 数据先行（G1）

    @Test
    @DisplayName("拿不到标记价时只产出 UNKNOWN，绝不按 0 价算成已爆仓")
    void missingPriceYieldsUnknownNotCritical() {
        given(shadowRepository.openPositions()).willReturn(List.of(position(null, 100d, 99.9d, 10d, 1_000d, 100d)));

        HealthRunService.RunResult result = service.run();

        assertThat(saved).isNotEmpty();
        assertThat(saved).noneMatch(s -> HealthLevel.CRITICAL.equals(s.level()));
        assertThat(result.blocking()).isFalse();
        assertThat(result.critical()).isZero();
        assertThat(result.unknown()).isEqualTo(1);
        Saved priceRule = ruleOf(HealthRules.POS_PRICE_STALE);
        assertThat(priceRule.level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(priceRule.message()).contains("拿不到该币标记价");
    }

    // ------------------------------------------------------------------ 持续性确认（G3）

    @Test
    @DisplayName("强平临近属于 immediate：首轮直接 CRITICAL 并阻断下单")
    void firstRoundCriticalIsCappedToWatch() {
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.of(0.005d));
        // 距强平 0.1%，远低于 2×mmr×lever = 10% 的绝对底线。
        given(shadowRepository.openPositions()).willReturn(List.of(position(100d, 100d, 99.9d, 10d, 1_000d, 100d)));

        HealthRunService.RunResult result = service.run();

        Saved liq = ruleOf(HealthRules.POS_LIQ_PROXIMITY);
        assertThat(liq.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(result.blocking()).isTrue();
        assertThat(result.warnEffective()).isGreaterThanOrEqualTo(1);
        verify(stateRepository, atLeastOnce()).upsert(any());
    }

    @Test
    @DisplayName("已确认 5 轮的 CRITICAL 不会被压级")
    void confirmedCriticalKeepsLevel() {
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.of(0.005d));
        given(shadowRepository.openPositions()).willReturn(List.of(position(100d, 100d, 99.9d, 10d, 1_000d, 100d)));
        given(stateRepository.find(HealthObjectKind.COIN, INST, HealthRules.POS_LIQ_PROXIMITY))
                .willReturn(Optional.of(state(HealthLevel.WARN, 5, 0)));

        service.run();

        // immediate 规则不受确认轮数约束，也不被单维度闸降级。
        assertThat(ruleOf(HealthRules.POS_LIQ_PROXIMITY).level()).isEqualTo(HealthLevel.CRITICAL);
    }

    // ------------------------------------------------------------------ 例外通道（M1）

    @Test
    @DisplayName("immediate 规则首轮就是 CRITICAL 并置阻断位，不受确认轮数约束")
    void immediateRuleFiresOnFirstRound() throws Exception {
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"10\",\"initOrdAmt\":\"100\","
                        + "\"ctVal\":\"0.01\",\"maxSafetyOrds\":\"0\",\"safetyOrdAmt\":\"100\","
                        + "\"pxSteps\":\"0.01\",\"slPct\":\"0.20\",\"tpPct\":\"0.05\"}")));
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.of(0.005d));
        given(tradeClient.positions("SWAP")).willReturn(List.of(exchangePosition(100d, 90.5d, 10d, 1_000d)));
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA))
                .willReturn(List.of(MAPPER.readTree("{\"algoId\":\"algo-1\",\"direction\":\"long\"}")));

        HealthRunService.RunResult result = service.run();

        Saved unprotected = ruleOf(HealthRules.DCA_UNPROTECTED);
        assertThat(unprotected.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(unprotected.blocking()).isTrue();
        assertThat(result.blocking()).isTrue();
        assertThat(result.warnEffective()).isGreaterThanOrEqualTo(1);
        // CRITICAL 落进旧表的 FAIL 档，前端与门禁都靠这一档。
        verify(shadowRepository).insertHealthDetail(any(), eq(HealthRules.DCA_UNPROTECTED), eq("FAIL"),
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any(), any(),
                eq(true), anyInt());
    }

    // ------------------------------------------------------------------ 维度闸（G6）

    @Test
    @DisplayName("账户回撤属于硬事实：直接 CRITICAL、不被单维度闸降级，但只提示不阻断下单")
    void singleDimensionDrawdownIsDowngraded() {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 8_000d, 7_000d, 0, nowMs(), "ok"));
        given(shadowRepository.portfolioEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(8_000d, 10_000d, -500d, nowMs()));
        // 确认轮数已攒够（第 6 轮），否则 G3 会先把 CRITICAL 压到 WATCH，测不到维度闸。
        given(stateRepository.find(HealthObjectKind.PORTFOLIO, "ACCOUNT", HealthRules.ACCOUNT_DRAWDOWN))
                .willReturn(Optional.of(state(HealthObjectKind.PORTFOLIO, "ACCOUNT",
                        HealthRules.ACCOUNT_DRAWDOWN, HealthLevel.WARN, 5, 0)));

        service.run();

        Saved drawdown = ruleOf(HealthRules.ACCOUNT_DRAWDOWN);
        assertThat(drawdown.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(drawdown.blocking()).isFalse();
        verify(verdictRepository, atLeastOnce()).insert(any(), eq(HealthObjectKind.PORTFOLIO), eq("ACCOUNT"),
                eq(HealthRules.ACCOUNT_DRAWDOWN), eq(HealthLevel.CRITICAL), eq(false), any(), any(), any(), any(),
                anyString(), anyString(), anyString());
        verify(shadowRepository).recordAccountEquity(anyLong(), eq(8_000d), eq(7_000d), eq(0));
    }

    @Test
    @DisplayName("实盘回撤只比实盘自己的峰值，不拿影子账本 5700 的峰值压 823 的实盘权益")
    void drawdownUsesRealEquitySeriesNotShadowPeak() {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 823d, 500d, 32, nowMs(), "ok"));
        given(shadowRepository.portfolioEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(724d, 5_700d, -12d, nowMs()));
        given(shadowRepository.accountEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(823d, 823d, 0d, nowMs()));

        HealthRunService.RunResult result = service.run();

        Saved drawdown = ruleOf(HealthRules.ACCOUNT_DRAWDOWN);
        assertThat(drawdown.level()).isEqualTo(HealthLevel.OK);
        assertThat(drawdown.message()).contains("实盘账户权益").doesNotContain("5700");
        verify(shadowRepository).recordAccountEquity(anyLong(), eq(823d), eq(500d), eq(32));
        assertThat(result.blocking()).isFalse();
    }

    @Test
    @DisplayName("实盘回撤 15% 以上只报 CRITICAL 告警，不再阻断下单")
    void realDrawdownCriticalDoesNotBlock() {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 8_000d, 7_000d, 0, nowMs(), "ok"));
        given(shadowRepository.accountEquityStats(anyLong()))
                .willReturn(new ShadowRepository.EquityStats(8_000d, 10_000d, 0d, nowMs()));

        HealthRunService.RunResult result = service.run();

        Saved drawdown = ruleOf(HealthRules.ACCOUNT_DRAWDOWN);
        assertThat(drawdown.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(drawdown.blocking()).isFalse();
        assertThat(result.blocking()).isFalse();
    }

    // ------------------------------------------------------------------ 可信度传递

    @Test
    @DisplayName("行情滞后时概率类结论带 DELAYED 可信度，而不是被当成好数据")
    void delayedDataPropagatesToQuality() {
        // 默认同步节奏下 1m K 线健康年龄是 7 分钟，降级线是 10.5 分钟；这里取 12 分钟，错过整整一轮同步。
        given(klineRepository.maxTs(anyString(), anyString(), anyString())).willReturn(nowMs() - 12L * 60_000L);
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.of(0.005d));
        // 3 倍杠杆下强平距离 33%，距强平 8%：概率路径（高于绝对底线）会给出 CRITICAL。
        given(shadowRepository.openPositions()).willReturn(List.of(position(100d, 100d, 92d, 3d, 300d, 100d)));

        service.run();

        Saved liq = ruleOf(HealthRules.POS_LIQ_PROXIMITY);
        assertThat(liq.quality()).isEqualTo(DataQuality.DELAYED);
    }

    // ------------------------------------------------------------------ 判据与数据管道对齐

    @Test
    @DisplayName("行情新鲜判据按数据管道节奏折算，不是按 K 线周期——否则每轮同步之间必然误判陈旧")
    void stalenessFollowsPipelineCadence() {
        // 默认：同步 5 分钟一轮 + 滞后 60 秒 + 一根 1m K 线 → 健康状态下最老 7 分钟。
        assertThat(HealthRunService.expectedKlineIntervalMs(300_000L, 60_000L)).isEqualTo(420_000L);
        // 同步调快到 1 分钟时，判据跟着收紧；调慢到 15 分钟时跟着放宽（下限仍是一根 K 线）。
        assertThat(HealthRunService.expectedKlineIntervalMs(60_000L, 30_000L)).isEqualTo(150_000L);
        assertThat(HealthRunService.expectedKlineIntervalMs(900_000L, 60_000L)).isEqualTo(1_020_000L);
        // 非法配置不能把判据变成「永远新鲜」或「永远陈旧」：同步间隔非正、滞后为负都退回默认值。
        assertThat(HealthRunService.expectedKlineIntervalMs(-1L, -1L)).isEqualTo(420_000L);
        assertThat(HealthRunService.expectedKlineIntervalMs(0L, 0L)).isEqualTo(360_000L);
    }

    // ------------------------------------------------------------------ 失败隔离

    @Test
    @DisplayName("整体采集失败只记一条 UNKNOWN，不抛异常也不假装全绿")
    void wholeRunFailureIsIsolated() {
        given(shadowRepository.openPositions()).willThrow(new IllegalStateException("数据库掉线"));

        HealthRunService.RunResult result = service.run();

        assertThat(result.unknown()).isEqualTo(1);
        assertThat(result.rules()).isEqualTo(1);
        assertThat(result.blocking()).isFalse();
        assertThat(result.summary()).contains("判定 1 条");
        assertThat(service.lastRunAtMs()).isPositive();
    }

    @Test
    @DisplayName("系统层在无对象时明说「没有需要校验的币」，不把空对应伪装成健康")
    void systemLayerSaysNothingToCheck() {
        service.run();

        assertThat(ruleOf(HealthRules.MARKET_DATA_FRESH).message()).contains("没有需要校验");
        assertThat(ruleOf(HealthRules.SHADOW_SCHEDULER).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("交易组接口失败率超 20% 报 WARN，行情组抖动不报")
    void tradeEndpointFailuresAreReported() {
        given(shadowRepository.apiOutcomeCountsByGroup(anyInt()))
                .willReturn(new long[] {100L, 0L, 50L, 20L});
        // SystemRules.apiErrorRate 的 objectId 是 "API"（不是 "SYS"），打桩必须对齐否则确认轮数攒不起来。
        given(stateRepository.find(HealthObjectKind.SYSTEM, "API", HealthRules.API_ERROR_RATE))
                .willReturn(Optional.of(state(HealthObjectKind.SYSTEM, "API", HealthRules.API_ERROR_RATE,
                        HealthLevel.WATCH, 2, 0)));

        service.run();

        assertThat(ruleOf(HealthRules.API_ERROR_RATE).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("规则目录与 HealthRules 同源，前端不再硬编码规则名")
    void ruleCatalogMatchesRegistry() {
        List<Map<String, Object>> catalog = service.ruleCatalog();

        assertThat(catalog).hasSize(HealthRules.all().size());
        assertThat(catalog).allSatisfy(row -> assertThat(row.keySet()).containsExactlyInAnyOrder(
                "id", "objectKind", "tag", "title", "description", "defaultAction", "blocking",
                "immediate"));
        assertThat(catalog.stream().map(row -> row.get("id")))
                .contains("DCA_UNPROTECTED", "POS_LIQ_PROXIMITY", "ACCOUNT_DRAWDOWN");
    }

    // ------------------------------------------------------------------ 夹具


    // ------------------------------------------------------------ 锚点价兜底

    @Test
    @DisplayName("真实账户可用时利用率用真实权益与真实已用保证金，不读影子账本占用")
    void realBasisUtilizationUsesRealEquityAndUsedMargin() {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 10_000d, 7_000d, 0, nowMs(), "ok"));
        given(shadowRepository.totalOpenMargin()).willReturn(9_000d);

        service.run();

        Saved util = ruleOf(HealthRules.UTILIZATION);
        assertThat(metricNumber(util, "utilizationPct")).isBetween(29.9d, 30.1d);
        assertThat(util.message()).contains("30.0%").doesNotContain("90");
        verify(shadowRepository, never()).totalOpenMargin();
    }

    @Test
    @DisplayName("真实账户可用时组合敞口与币种体检只覆盖真实仓，影子模拟仓不参与")
    void realBasisExposureExcludesShadowPositionsAndCoins() throws Exception {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 10_000d, 9_000d, 1, nowMs(), "ok"));
        given(shadowRepository.openPositions()).willReturn(List.of(
                positionOn("CAP-USDT-SWAP", 100d, 100d, 99.9d, 10d, 5_000d, 500d)));
        given(tradeClient.positions("SWAP")).willReturn(List.of(
                exchangePositionOn("ANTHROPIC-USDT-SWAP", 100d, 70d, 3d, 1_000d)));

        service.run();

        assertThat(saved).noneMatch(s -> "CAP-USDT-SWAP".equals(s.id()));
        List<Saved> exposures = rulesOf(HealthRules.COIN_EXPOSURE);
        assertThat(exposures).extracting(Saved::id).containsExactly("ANTHROPIC-USDT-SWAP");
        assertThat(metricNumber(exposures.get(0), "totalNotionalUsd")).isBetween(999d, 1_001d);
        Saved cluster = ruleOf(HealthRules.CLUSTER_EXPOSURE);
        assertThat(cluster.metric()).doesNotContain("CAP-USDT-SWAP");
        assertThat(metricNumber(cluster, "notionalUsd")).isBetween(999d, 1_001d);
    }

    @Test
    @DisplayName("同一币上真实仓与影子仓并存时，真实基准只按真实仓判定，不被影子强平风险污染")
    void realBasisCoinHealthIgnoresShadowPositionOnSameInst() throws Exception {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(true, 10_000d, 9_000d, 1, nowMs(), "ok"));
        given(positionTierService.mmrFor(anyString(), anyDouble())).willReturn(OptionalDouble.of(0.005d));
        given(shadowRepository.openPositions()).willReturn(List.of(position(100d, 100d, 99.9d, 10d, 1_000d, 100d)));
        given(tradeClient.positions("SWAP")).willReturn(List.of(exchangePosition(100d, 50d, 3d, 300d)));

        service.run();

        Saved liq = ruleOf(HealthRules.POS_LIQ_PROXIMITY);
        assertThat(liq.level()).isNotEqualTo(HealthLevel.CRITICAL);
        assertThat(liq.metric()).doesNotContain("coinPositions");
        assertThat(ruleOf(HealthRules.POS_PRICE_STALE).metric()).doesNotContain("coinPositions");
    }

    @Test
    @DisplayName("真实账户不可用时回退影子账本，且权益、占用、敞口、回撤全部保持影子口径")
    void shadowBasisFallbackStaysConsistent() throws Exception {
        given(realAccountSource.funds())
                .willReturn(new RealAccountSource.Funds(false, 0d, 0d, 0, nowMs(), "unavailable"));
        given(shadowRepository.totalOpenMargin()).willReturn(2_000d);
        given(shadowRepository.openPositions()).willReturn(List.of(position(100d, 100d, 90d, 3d, 500d, 166d)));
        given(tradeClient.positions("SWAP")).willReturn(List.of(exchangePosition(100d, 50d, 3d, 5_000d)));

        service.run();

        assertThat(metricNumber(ruleOf(HealthRules.UTILIZATION), "utilizationPct")).isBetween(19.9d, 20.1d);
        Saved exposure = ruleOf(HealthRules.COIN_EXPOSURE);
        assertThat(exposure.id()).isEqualTo(INST);
        assertThat(metricNumber(exposure, "totalNotionalUsd")).isBetween(499d, 501d);
        assertThat(metricString(ruleOf(HealthRules.ACCOUNT_DRAWDOWN), "basis")).isEqualTo("SHADOW");
        assertThat(ruleOf(HealthRules.POS_PRICE_STALE).metric()).doesNotContain("coinPositions");
    }

    @Test
    @DisplayName("机器人挂在既无持仓也无影子价的币上时，用最新收盘价补锚点，不让整组规则失明")
    void botWithoutPositionFallsBackToLastClose() {
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"5\",\"initOrdAmt\":\"3\","
                        + "\"ctVal\":\"10\",\"maxSafetyOrds\":\"15\",\"safetyOrdAmt\":\"3\","
                        + "\"pxSteps\":\"0.03\",\"volMult\":\"1.1\",\"tpPrice\":\"0.83\"}")));
        // 交易所持仓与影子价都拿不到（真实场景：机器人空仓在挂单，或该币不在影子账本里）。
        given(tradeClient.positions("SWAP")).willReturn(List.of());
        given(shadowEngine.lastPrice(anyString())).willReturn(0d);
        given(klineRepository.query(eq(INST), eq("1m"), eq(KlineType.CANDLE.name()), any(), any(), anyInt(),
                anyBoolean())).willReturn(List.of(kline(0.8d)));

        service.run();

        // 锚点有了，计划就能建起来：三块依赖计划的规则不再「缺少层位计划」。
        assertThat(ruleOf(HealthRules.DCA_SURVIVAL).level()).isNotEqualTo(HealthLevel.UNKNOWN);
        assertThat(ruleOf(HealthRules.DCA_SURVIVAL).message()).doesNotContain("缺少层位计划");
        assertThat(ruleOf(HealthRules.DCA_LAYER_FIT).level()).isNotEqualTo(HealthLevel.UNKNOWN);
        assertThat(ruleOf(HealthRules.DCA_BUDGET).level()).isNotEqualTo(HealthLevel.UNKNOWN);
        // 该机器人没设止损，止损相关的两条必须走「不适用」而不是编一个结论。
        assertThat(ruleOf(HealthRules.DCA_UNPROTECTED).message()).contains("未设止损");
    }

    @Test
    @DisplayName("连收盘价都取不到时仍然只报 UNKNOWN，不猜一个锚点")
    void missingLastCloseKeepsPlanUnknown() {
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"5\",\"initOrdAmt\":\"3\","
                        + "\"ctVal\":\"10\",\"maxSafetyOrds\":\"2\",\"pxSteps\":\"0.03\"}")));
        given(klineRepository.query(anyString(), anyString(), anyString(), any(), any(), anyInt(), anyBoolean()))
                .willReturn(List.of());

        service.run();

        Saved survival = ruleOf(HealthRules.DCA_SURVIVAL);
        assertThat(survival.level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(survival.message()).contains("缺少层位计划");
    }


    @Test
    @DisplayName("空仓时快照里的绝对止盈价不拿来对现价折算，宁可判「无止盈」")
    void tpPriceIsNotRescaledAgainstCurrentPrice() {
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"5\",\"initOrdAmt\":\"3\","
                        + "\"ctVal\":\"10\",\"maxSafetyOrds\":\"2\",\"pxSteps\":\"0.03\","
                        + "\"tpPrice\":\"0.997\"}")));
        given(klineRepository.query(anyString(), anyString(), anyString(), any(), any(), anyInt(), anyBoolean()))
                .willReturn(List.of(kline(0.8d)));

        service.run();

        // 建仓均价 1.0 时的 0.3% 止盈，对现价 0.8 会折算成 24.6%——那是假安全，必须不出现。
        Saved tp = ruleOf(HealthRules.DCA_TP_FIT);
        assertThat(tp.message()).contains("不适用");
        assertThat(tp.message()).doesNotContain("覆盖成本");
        assertThat(tp.level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("有持仓时按加权均价折算绝对止盈价，0.3% 的止盈就是 30bps")
    void tpPriceUsesPositionAverageWhenPresent() throws Exception {
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"5\",\"initOrdAmt\":\"3\","
                        + "\"ctVal\":\"10\",\"maxSafetyOrds\":\"2\",\"pxSteps\":\"0.03\","
                        + "\"tpPrice\":\"0.997\"}")));
        given(tradeClient.positions("SWAP")).willReturn(List.of(exchangePosition(1.0d, 0.5d, 5d, 1_000d)));

        service.run();

        Saved tp = ruleOf(HealthRules.DCA_TP_FIT);
        assertThat(tp.message()).contains("30.0 bps").doesNotContain("不适用");
    }

    @Test
    @DisplayName("账户持仓接口看不到机器人仓位时，用机器人自己的持仓均价折算止盈")
    void botPositionsArePreferredOverAccountPositions() throws Exception {
        given(coinProfileService.latestAll(anyList())).willReturn(Map.of(INST, profile(3.0d)));
        given(dcaBotService.liveBots()).willReturn(List.of(bot(
                "{\"direction\":\"long\",\"leverage\":\"5\",\"initOrdAmt\":\"3\","
                        + "\"ctVal\":\"10\",\"maxSafetyOrds\":\"2\",\"pxSteps\":\"0.03\","
                        + "\"tpPrice\":\"0.997\"}")));
        // 账户持仓接口返回空表——实测多台机器人在这里看不到，不能因此判成「无仓位」。
        given(tradeClient.positions("SWAP")).willReturn(List.of());
        given(martingaleBotService.positions(ALGO)).willReturn(List.of(botPosition(1.0d, 5d, 1_000d)));

        service.run();

        Saved tp = ruleOf(HealthRules.DCA_TP_FIT);
        assertThat(tp.message()).contains("30.0 bps").doesNotContain("不适用");
    }

    private static KlineRow kline(double close) {
        return new KlineRow(KlineType.CANDLE.name(), INST, "1m", nowMs() - 60_000L, "SWAP", close, close, close,
                close, 1d, 1d, close, true);
    }

    private static long nowMs() {
        return Instant.now().toEpochMilli();
    }

    private static OffsetDateTime at(long ms) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC);
    }

    private static ShadowPositionRow position(Double markPx, double entryPx, double liqPx, double leverage,
            double notionalUsd, double marginUsd) {
        return positionOn(INST, markPx, entryPx, liqPx, leverage, notionalUsd, marginUsd);
    }

    private static ShadowPositionRow positionOn(String instId, Double markPx, double entryPx, double liqPx,
            double leverage, double notionalUsd, double marginUsd) {
        return new ShadowPositionRow(1L, null, instId, StrategyParams.LONG, 1d, entryPx, markPx, notionalUsd, 0d,
                leverage, liqPx, marginUsd, "OPEN", at(nowMs() - 3_600_000L), at(nowMs()), null);
    }

    private static DcaBotRow bot(String paramsJson) {
        return new DcaBotRow(ALGO, INST, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, "long",
                DcaBotRow.STATE_RUNNING, at(nowMs() - 600_000L), paramsJson, 1, 100d, 1_000d, 1,
                nowMs() - 3_600_000L, at(nowMs() - 3_600_000L), at(nowMs()), null, null,
                DcaBotRow.SOURCE_CREATE);
    }

    /** 机器人自己那条线的持仓（/tradingBot/dca/position-details 的字段形状）。 */
    private static JsonNode botPosition(double avgPx, double leverage, double notionalUsd) throws Exception {
        return MAPPER.readTree("{\"algoId\":\"" + ALGO + "\",\"instId\":\"" + INST + "\","
                + "\"avgPx\":\"" + avgPx + "\",\"sz\":\"1\",\"liqPx\":\"0.5\","
                + "\"notionalUsd\":\"" + notionalUsd + "\",\"lever\":\"" + leverage + "\"}");
    }

    private static JsonNode exchangePosition(double avgPx, double liqPx, double leverage, double notionalUsd)
            throws Exception {
        return exchangePositionOn(INST, avgPx, liqPx, leverage, notionalUsd);
    }

    private static JsonNode exchangePositionOn(String instId, double avgPx, double liqPx, double leverage,
            double notionalUsd) throws Exception {
        return MAPPER.readTree("{\"instId\":\"" + instId + "\",\"pos\":\"1\",\"posSide\":\"long\","
                + "\"avgPx\":\"" + avgPx + "\",\"markPx\":\"100\",\"liqPx\":\"" + liqPx + "\","
                + "\"notionalUsd\":\"" + notionalUsd + "\",\"lever\":\"" + leverage + "\"}");
    }

    private static PortfolioSnapshotRow portfolio(double equity) {
        return new PortfolioSnapshotRow(1L, nowMs(), equity, equity, 0, 0d, 0d, 0d, at(nowMs()));
    }

    private static CoinProfile profile(double sigmaPct) {
        long now = nowMs();
        return new CoinProfile(INST, 7, at(now - 3_600_000L), now - 86_400_000L, now, sigmaPct, 0.5d, 0.02d, 3,
                1.0d, CoinProfile.VOL_NORMAL, 0.3d, 0.5d, 5.0d, 3_600_000L, 5d, 20d, 100_000_000d,
                CoinProfile.TIER_A, 1.0d, 1.0d, 1.0d, 5.0d, null, null, 1.0d, 0.5d, 60, CoinProfile.SOURCE_SELF,
                false, 0.01d, 0.1d, 1d, 1d, 100d, CoinProfile.QUALITY_GOOD, "{}");
    }

    private static HealthStateRow state(String level, int confirm, int release) {
        return state(HealthObjectKind.COIN, INST, HealthRules.POS_LIQ_PROXIMITY, level, confirm, release);
    }

    private static HealthStateRow state(String kind, String id, String rule, String level, int confirm,
            int release) {
        return new HealthStateRow(kind, id, rule, level, null, confirm, release, at(nowMs() - 60_000L),
                null, null, null, null, null);
    }

    private Saved ruleOf(String ruleId) {
        return saved.stream().filter(row -> ruleId.equals(row.rule())).findFirst()
                .orElseThrow(() -> new AssertionError("没有落库的判定：" + ruleId));
    }

    private List<Saved> rulesOf(String ruleId) {
        return saved.stream().filter(row -> ruleId.equals(row.rule())).toList();
    }

    private static double metricNumber(Saved row, String field) {
        try {
            return MAPPER.readTree(row.metric()).path(field).asDouble();
        } catch (Exception ex) {
            throw new AssertionError("无法解析 metric." + field + "：" + row.metric(), ex);
        }
    }

    private static String metricString(Saved row, String field) {
        try {
            return MAPPER.readTree(row.metric()).path(field).asText();
        } catch (Exception ex) {
            throw new AssertionError("无法解析 metric." + field + "：" + row.metric(), ex);
        }
    }
}
