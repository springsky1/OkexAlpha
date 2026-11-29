package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthVerdictRow;
import com.okexalpha.domain.KlineRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 回填的验收。这里每一项都对应一次「准确率会被污染」的真实机会：
 * 拿双向最大波动判多头强平、证据缺失时猜一个默认距离、组合层硬塞一个价格、
 * 以及把 24 小时的数据当 1 小时用。
 */
class VerdictBackfillJobTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final OffsetDateTime CHECKED_AT = OffsetDateTime.parse("2024-01-01T00:00:00Z");

    private final ObjectMapper mapper = new ObjectMapper();
    private HealthVerdictRepository verdictRepository;
    private KlineRepository klineRepository;
    private DcaBotRepository dcaBotRepository;
    private VerdictBackfillJob job;

    @BeforeEach
    void setUp() {
        verdictRepository = mock(HealthVerdictRepository.class);
        klineRepository = mock(KlineRepository.class);
        dcaBotRepository = mock(DcaBotRepository.class);
        job = new VerdictBackfillJob(verdictRepository, klineRepository, dcaBotRepository, mapper);
    }

    private static KlineRow bar(long tsMs, double low, double high) {
        return new KlineRow("CANDLE", "BTC-USDT-SWAP", "1m", tsMs, "SWAP", high, high, low, high,
                1d, 1d, 1d, true);
    }

    private static HealthVerdictRow verdict(String kind, String objectId, String metricJson) {
        return new HealthVerdictRow(1L, CHECKED_AT, kind, objectId, "POS_LIQ_PROXIMITY", "WARN", false,
                Double.NaN, Double.NaN, 3, null, "GOOD", "m", metricJson, null, null, null, null, null);
    }

    private static JsonNode json(ObjectMapper mapper, String text) {
        return mapper.readTree(text);
    }

    @Test
    @DisplayName("level 优先取强平价，按 refPx 折成距离与方向")
    void levelUsesLiqPrice() {
        JsonNode metric = json(mapper, "{\"markPx\":100,\"liqPx\":95}");

        VerdictBackfillJob.Level level = VerdictBackfillJob.level(metric, 100d);

        assertThat(level).isNotNull();
        assertThat(level.distancePct()).isEqualTo(5d);
        assertThat(level.direction()).isEqualTo(-1);
    }

    @Test
    @DisplayName("level 在强平价与标记价相同时视为无效，不返回 0 距离")
    void levelSkipsDegeneratePrice() {
        JsonNode metric = json(mapper, "{\"markPx\":100,\"liqPx\":100,\"distToLiqPct\":4}");

        VerdictBackfillJob.Level level = VerdictBackfillJob.level(metric, 100d);

        assertThat(level).isNotNull();
        assertThat(level.distancePct()).isEqualTo(4d);
        assertThat(level.direction()).isZero();
    }

    @Test
    @DisplayName("level 证据全缺时返回 null，绝不用默认值兜")
    void levelWithoutEvidenceIsNull() {
        assertThat(VerdictBackfillJob.level(null, 100d)).isNull();
        assertThat(VerdictBackfillJob.level(json(mapper, "{\"markPx\":100}"), 100d)).isNull();
    }

    @Test
    @DisplayName("judge 方向明确时只看被威胁那一边")
    void judgeOnlyLooksAtThreatenedSide() {
        // 多头：下跌 3% 才算走到强平，向上的拉升不该被算成命中
        List<KlineRow> bars = List.of(bar(T0, 97d, 120d));
        VerdictBackfillJob.Level level = new VerdictBackfillJob.Level(5d, -1);

        assertThat(VerdictBackfillJob.judge(bars, T0 + 3600_000L, 100d, level))
                .isEqualTo(VerdictBackfillJob.MISS);
    }

    @Test
    @DisplayName("judge 跌破即命中，且只统计窗口内的 bar")
    void judgeHitsWithinWindow() {
        VerdictBackfillJob.Level level = new VerdictBackfillJob.Level(5d, -1);
        List<KlineRow> inside = List.of(bar(T0, 94d, 100d));
        // 窗口内只跌了 1%（未到 5%），真正跌到 10% 的那根在 2 小时后，必须被忽略
        List<KlineRow> outside = List.of(bar(T0, 99d, 100d), bar(T0 + 2 * 3600_000L, 90d, 100d));

        assertThat(VerdictBackfillJob.judge(inside, T0 + 3600_000L, 100d, level))
                .isEqualTo(VerdictBackfillJob.HIT);
        assertThat(VerdictBackfillJob.judge(outside, T0 + 3600_000L, 100d, level))
                .isEqualTo(VerdictBackfillJob.MISS);
    }

    @Test
    @DisplayName("judge 方向不明时取双向最大幅度")
    void judgeBidirectional() {
        List<KlineRow> bars = List.of(bar(T0, 100d, 106d));

        assertThat(VerdictBackfillJob.judge(bars, T0 + 3600_000L, 100d, new VerdictBackfillJob.Level(5d, 0)))
                .isEqualTo(VerdictBackfillJob.HIT);
    }

    @Test
    @DisplayName("judge 没有任何 bar 时写 UNKNOWN，不写 MISS")
    void judgeEmptyIsUnknown() {
        assertThat(VerdictBackfillJob.judge(List.of(), T0, 100d, new VerdictBackfillJob.Level(5d, -1)))
                .isEqualTo(VerdictBackfillJob.UNKNOWN);
    }

    @Test
    @DisplayName("组合层/系统层没有价格路径，直接标 N/A 离开队列")
    void portfolioVerdictIsNotApplicable() {
        HealthVerdictRow row = verdict(HealthObjectKind.PORTFOLIO, "ACCOUNT", "{}");

        assertThat(job.backfillOne(row)).isFalse();
        verify(verdictRepository).backfillOutcome(1L, "24h", VerdictBackfillJob.NOT_APPLICABLE);
        verify(klineRepository, never()).query(anyString(), anyString(), anyString(), anyLong(), anyLong(),
                anyInt(), eq(false));
    }

    @Test
    @DisplayName("机器人判定顺着 algoId 回查标的，查不到也不猜")
    void botVerdictResolvesInstId() {
        given(dcaBotRepository.find("algo-1")).willReturn(null);

        assertThat(job.backfillOne(verdict(HealthObjectKind.BOT, "algo-1", "{}"))).isFalse();
        verify(klineRepository, never()).query(anyString(), anyString(), anyString(), anyLong(), anyLong(),
                anyInt(), eq(false));
    }

    @Test
    @DisplayName("拿到 K 线后三档一起写，读完 24 小时只为封顶一次查询")
    void fillsThreeHorizons() {
        given(dcaBotRepository.find("algo-2")).willReturn(new DcaBotRow("algo-2", "ETH-USDT-SWAP",
                "contract_dca", "long", "running", CHECKED_AT, "{}", 1, 100d, 500d, 2, T0, CHECKED_AT,
                CHECKED_AT, null, null, "CREATE"));
        given(klineRepository.query("ETH-USDT-SWAP", "1m", "CANDLE", CHECKED_AT.toInstant().toEpochMilli(),
                CHECKED_AT.toInstant().toEpochMilli() + 24L * 3600_000L, 1500, false))
                .willReturn(List.of(bar(CHECKED_AT.toInstant().toEpochMilli() + 60_000L, 94d, 101d)));

        boolean written = job.backfillOne(verdict(HealthObjectKind.BOT, "algo-2",
                "{\"markPx\":100,\"stopPx\":95}"));

        assertThat(written).isTrue();
        verify(verdictRepository).backfillOutcome(1L, "1h", VerdictBackfillJob.HIT);
        verify(verdictRepository).backfillOutcome(1L, "4h", VerdictBackfillJob.HIT);
        verify(verdictRepository).backfillOutcome(1L, "24h", VerdictBackfillJob.HIT);
    }

    @Test
    @DisplayName("没有 K 线时三档都写 UNKNOWN，让准确率不被猜测污染")
    void noBarsWritesUnknown() {
        given(klineRepository.query(anyString(), anyString(), anyString(), anyLong(), anyLong(), anyInt(),
                eq(false))).willReturn(List.of());

        assertThat(job.backfillOne(verdict(HealthObjectKind.COIN, "BTC-USDT-SWAP", "{\"markPx\":100}")))
                .isTrue();
        verify(verdictRepository).backfillOutcome(1L, "1h", VerdictBackfillJob.UNKNOWN);
        verify(verdictRepository).backfillOutcome(1L, "4h", VerdictBackfillJob.UNKNOWN);
        verify(verdictRepository).backfillOutcome(1L, "24h", VerdictBackfillJob.UNKNOWN);
    }

    @Test
    @DisplayName("backfill 单条异常只记数，不中断整批")
    void backfillSurvivesSingleFailure() {
        given(verdictRepository.pendingOutcome(10)).willReturn(List.of(
                verdict(HealthObjectKind.COIN, "BTC-USDT-SWAP", "{\"markPx\":100}"),
                verdict(HealthObjectKind.PORTFOLIO, "ACCOUNT", "{}")));
        given(klineRepository.query(anyString(), anyString(), anyString(), anyLong(), anyLong(), anyInt(),
                eq(false))).willThrow(new IllegalStateException("db down"));

        VerdictBackfillJob.Result result = job.backfill(10);

        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(result.unknown()).isEqualTo(1);
    }
}
