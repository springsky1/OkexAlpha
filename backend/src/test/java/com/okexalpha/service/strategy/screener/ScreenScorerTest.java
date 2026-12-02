package com.okexalpha.service.strategy.screener;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.CoinProfile;

/**
 * 筛选打分器：硬过滤原因码 + 分位加权打分。
 *
 * <p>这一层是纯函数，不碰数据库也不读配置：所有阈值从参数传入，
 * 「现在几点」也由调用方给。这样才能对时区、跨轮漂移这些事写确定性断言。</p>
 */
class ScreenScorerTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY_MS = 24L * 3600 * 1000;

    private final ScreenScorer scorer = new ScreenScorer();

    private static ScreenScorer.Params params() {
        return ScreenScorer.Params.defaults();
    }

    private static ScreenScorer.Weights weights() {
        return ScreenScorer.Weights.defaults();
    }

    // ---------------------------------------------------------------- 硬过滤

    private String rejectOf(ScreenScorer.Candidate candidate) {
        List<ScreenScorer.Scored> out = scorer.score(List.of(candidate), params(), weights(), NOW);
        assertThat(out).hasSize(1);
        assertThat(out.get(0).passed()).isFalse();
        assertThat(out.get(0).score()).isNull();
        assertThat(out.get(0).rank()).isNull();
        return out.get(0).rejectCode();
    }

    @Test
    @DisplayName("非 USDT 永续直接出局")
    void rejectsNonUsdtSwap() {
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDC-SWAP", NOW - 400 * DAY_MS, 20d, true,
                new Prof("BTC-USDC-SWAP").build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_NOT_USDT_SWAP);
    }

    @Test
    @DisplayName("最小下单量不可用等于不能下单")
    void rejectsUntradable() {
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, false,
                new Prof("BTC-USDT-SWAP").build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_NOT_TRADABLE);
    }

    @Test
    @DisplayName("上市不足 180 天出局；上市时间缺失也按不合格处理")
    void rejectsTooYoung() {
        assertThat(rejectOf(new ScreenScorer.Candidate("NEW-USDT-SWAP", NOW - 30 * DAY_MS, 20d, true,
                new Prof("NEW-USDT-SWAP").build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_TOO_YOUNG);
        assertThat(rejectOf(new ScreenScorer.Candidate("NOLIST-USDT-SWAP", null, 20d, true,
                new Prof("NOLIST-USDT-SWAP").build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_TOO_YOUNG);
    }

    @Test
    @DisplayName("杠杆上限低于 5 倍出局：仓位太小根本摊不开")
    void rejectsLowLever() {
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 3d, true,
                new Prof("BTC-USDT-SWAP").build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_LEVER_TOO_LOW);
    }

    @Test
    @DisplayName("没有画像等于没依据，不打分")
    void rejectsNoProfile() {
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                null, 100d))).isEqualTo(ScreenerDefaults.REJECT_NO_PROFILE);
    }

    @Test
    @DisplayName("画像超过一小时未刷新视为过期")
    void rejectsStaleProfile() {
        Prof stale = new Prof("BTC-USDT-SWAP");
        stale.computedAt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW - 3 * 3600_000L), ZoneOffset.UTC);
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                stale.build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_PROFILE_STALE);
    }

    @Test
    @DisplayName("画像自报样本不足时不能拿来选币")
    void rejectsInsufficientProfile() {
        Prof weak = new Prof("BTC-USDT-SWAP");
        weak.insufficient = true;
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                weak.build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_PROFILE_INSUFFICIENT);
    }

    @Test
    @DisplayName("1H K 线覆盖率不足 98% 出局：形态与回归都不可信")
    void rejectsThinData() {
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                new Prof("BTC-USDT-SWAP").build(), 90d))).isEqualTo(ScreenerDefaults.REJECT_DATA_INSUFFICIENT);
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                new Prof("BTC-USDT-SWAP").build(), null))).isEqualTo(ScreenerDefaults.REJECT_DATA_INSUFFICIENT);
    }

    @Test
    @DisplayName("流动性只有 A/B 两档够格")
    void rejectsIlliquid() {
        Prof thin = new Prof("BTC-USDT-SWAP");
        thin.liqTier = CoinProfile.TIER_C;
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                thin.build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_TOO_ILLIQUID);
    }

    @Test
    @DisplayName("中位点差超过 8bp 出局")
    void rejectsWideSpread() {
        Prof wide = new Prof("BTC-USDT-SWAP");
        wide.spreadBpsMed = 12d;
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                wide.build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_SPREAD_TOO_WIDE);
    }

    @Test
    @DisplayName("盘口深度不足 0.3 出局")
    void rejectsThinBook() {
        Prof thin = new Prof("BTC-USDT-SWAP");
        thin.depthRatio = 0.1d;
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true,
                thin.build(), 100d))).isEqualTo(ScreenerDefaults.REJECT_BOOK_TOO_THIN);
    }

    @Test
    @DisplayName("多个条件同时不满足时报最靠前的那个：原因码必须唯一确定")
    void rejectCodeIsDeterministic() {
        Prof bad = new Prof("BTC-USDC-SWAP");
        bad.spreadBpsMed = 99d;
        bad.liqTier = CoinProfile.TIER_C;
        assertThat(rejectOf(new ScreenScorer.Candidate("BTC-USDC-SWAP", NOW - 10 * DAY_MS, 1d, false,
                bad.build(), 10d))).isEqualTo(ScreenerDefaults.REJECT_NOT_USDT_SWAP);
    }

    // ------------------------------------------------------------------ 打分

    @Test
    @DisplayName("通过者拿 0~100 分并按分数倒序排 1..n")
    void scoresAndRanksPassers() {
        // AAA 在每个因子上都是「最好」：成交额最高、点差/冲击最低、波动率最高（波动率是正向因子）
        List<ScreenScorer.Scored> out = scorer.score(List.of(
                cand("AAA-USDT-SWAP", 2.5d, 2d, 1d, 300_000_000d),
                cand("BBB-USDT-SWAP", 1.5d, 5d, 3d, 80_000_000d),
                cand("CCC-USDT-SWAP", 1.0d, 7d, 6d, 20_000_000d)),
                params(), weights(), NOW);

        assertThat(out).allMatch(ScreenScorer.Scored::passed);
        assertThat(out).allMatch(s -> s.score() >= 0d && s.score() <= 100d);
        assertThat(out.get(0).instId()).isEqualTo("AAA-USDT-SWAP");
        assertThat(out.get(0).rank()).isEqualTo(1);
        assertThat(out.get(2).instId()).isEqualTo("CCC-USDT-SWAP");
        assertThat(out.get(2).rank()).isEqualTo(3);
        // 分数必须严格递减：分数相同说明归一化把差距吃掉了
        assertThat(out.get(0).score()).isGreaterThan(out.get(1).score());
        assertThat(out.get(1).score()).isGreaterThan(out.get(2).score());
    }

    @Test
    @DisplayName("负向因子方向正确：点差越宽分越低")
    void negativeFactorDirection() {
        ScreenScorer.Scored tight = scorer.score(List.of(cand("T-USDT-SWAP", 1d, 1d, 1d, 50_000_000d),
                cand("W-USDT-SWAP", 1d, 7d, 1d, 50_000_000d)), params(), weights(), NOW).get(0);
        assertThat(tight.instId()).isEqualTo("T-USDT-SWAP");
        assertThat(tight.rank()).isEqualTo(1);
    }

    @Test
    @DisplayName("成分明细落库：每个因子都有原始值、分位和贡献，缺数据的因子显式标 null")
    void componentsCarryEvidence() {
        Prof noSigma = new Prof("NOSIGMA-USDT-SWAP");
        noSigma.sigma1hPct = null;
        ScreenScorer.Scored s = scorer.score(List.of(
                new ScreenScorer.Candidate("NOSIGMA-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true, noSigma.build(), 100d),
                cand("OK-USDT-SWAP", 1.2d, 3d, 2d, 60_000_000d)),
                params(), weights(), NOW).stream()
                .filter(x -> x.instId().equals("NOSIGMA-USDT-SWAP")).findFirst().orElseThrow();

        Map<String, Object> sigma = map(s.components(), "sigma");
        assertThat(sigma.get("null")).isEqualTo(true);
        assertThat(sigma.get("contribution")).isEqualTo(0.0d);
        assertThat(map(s.components(), "turnover").get("raw")).isNotNull();
        assertThat(s.components()).containsKey("rawScore");
    }

    @Test
    @DisplayName("落选者不进排序，rank 全为 null——不能让被过滤的币占名次")
    void rejectedDoNotTakeRanks() {
        Prof bad = new Prof("BAD-USDT-SWAP");
        bad.liqTier = CoinProfile.TIER_C;
        List<ScreenScorer.Scored> out = scorer.score(List.of(
                new ScreenScorer.Candidate("BAD-USDT-SWAP", NOW - 400 * DAY_MS, 20d, true, bad.build(), 100d),
                cand("AAA-USDT-SWAP", 1d, 2d, 1d, 90_000_000d),
                cand("BBB-USDT-SWAP", 1d, 3d, 2d, 40_000_000d)), params(), weights(), NOW);

        assertThat(out.stream().filter(x -> !x.passed()).map(ScreenScorer.Scored::rank)).containsOnlyNulls();
        assertThat(out.stream().filter(ScreenScorer.Scored::passed).map(ScreenScorer.Scored::rank))
                .containsExactly(1, 2);
    }

    @Test
    @DisplayName("空池返回空表，不抛异常")
    void emptyUniverseIsFine() {
        assertThat(scorer.score(List.of(), params(), weights(), NOW)).isEmpty();
        assertThat(scorer.score(null, params(), weights(), NOW)).isEmpty();
    }

    @Test
    @DisplayName("权重全零时不做除法：给 0 分而不是 NaN 或虚假的 100")
    void zeroWeightsDoNotExplode() {
        ScreenScorer.Weights zero = new ScreenScorer.Weights(0d, 0d, 0d, 0d, 0d);
        List<ScreenScorer.Scored> out = scorer.score(List.of(
                cand("AAA-USDT-SWAP", 1d, 2d, 1d, 90_000_000d),
                cand("BBB-USDT-SWAP", 1d, 3d, 2d, 40_000_000d)), params(), zero, NOW);

        assertThat(out).allMatch(s -> s.score() == 0d);
    }

    // ------------------------------------------------------------------ 辅助

    /** 造一个默认合格的候选（流动性/点差/冲击/成交量按参数给）。 */
    private static ScreenScorer.Candidate cand(String instId, double sigma, double spread, double impact,
            double turnover) {
        Prof p = new Prof(instId);
        p.sigma1hPct = sigma;
        p.spreadBpsMed = spread;
        p.exitImpactBps = impact;
        p.turnoverUsd24h = turnover;
        return new ScreenScorer.Candidate(instId, NOW - 400 * DAY_MS, 20d, true, p.build(), 100d);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> components, String key) {
        return (Map<String, Object>) components.get(key);
    }

    /** CoinProfile 有 37 个分量，测试里逐个具名构造太啰嗦，用一个可变壳子给默认值。 */
    private static final class Prof {
        final String instId;
        OffsetDateTime computedAt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
        Double sigma1hPct = 1.2d;
        Double spreadBpsMed = 3d;
        Double turnoverUsd24h = 100_000_000d;
        String liqTier = CoinProfile.TIER_A;
        Double depthRatio = 0.8d;
        Double exitImpactBps = 5d;
        Double maxAdverseBounce30d = 2d;
        boolean insufficient = false;

        Prof(String instId) {
            this.instId = instId;
        }

        CoinProfile build() {
            return new CoinProfile(instId, 1, computedAt, NOW - 30 * DAY_MS, NOW,
                    sigma1hPct, 0.6d, 0.4d, 3, 1.0d, CoinProfile.VOL_NORMAL,
                    0.4d, 0.5d, maxAdverseBounce30d, 3_600_000L,
                    spreadBpsMed, spreadBpsMed * 3, turnoverUsd24h, liqTier, depthRatio,
                    1.0d, 1.0d, exitImpactBps,
                    0.0d, 0.01d, 0.02d, 0.5d,
                    45, CoinProfile.SOURCE_SELF, insufficient,
                    0.01d, 0.1d, 0.1d, 10d, 25d, CoinProfile.QUALITY_GOOD, "{}");
        }
    }
}