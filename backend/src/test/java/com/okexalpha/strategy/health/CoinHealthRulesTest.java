package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import com.okexalpha.domain.CoinProfile;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 按币规则的验收：重点不是「算得对」，而是「同一距离对不同币给出不同结论」。
 * 这正是旧实现（固定 15% 强平距离）最致命的地方。
 */
class CoinHealthRulesTest {

    private static final long NOW = 1_700_000_000_000L;

    private static CoinProfile profile(double sigmaPct) {
        return profile(sigmaPct, null);
    }

    private static CoinProfile profile(double sigmaPct, Double fundingPctl95) {
        return profile(sigmaPct, fundingPctl95, 1.0d, 5.0d);
    }

    private static CoinProfile profile(double sigmaPct, Double fundingPctl95, Double depthRatio, Double exitImpactBps) {
        return new CoinProfile("BTC-USDT-SWAP", 1, OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                NOW - 86_400_000L, NOW, sigmaPct, 0.5d, 0.02d, 3, 1.0d, CoinProfile.VOL_NORMAL, 0.3d, 0.5d,
                5.0d, 3_600_000L, null, null, 100_000_000d, CoinProfile.TIER_A, depthRatio, 1.0d, 1.0d, exitImpactBps,
                null, fundingPctl95, 1.0d, 0.5d, 60, CoinProfile.SOURCE_SELF, false, 0.01d, 0.1d, 1d, 1d, 100d,
                CoinProfile.QUALITY_GOOD, "{}");
    }

    /** 测试用上下文构造器：只改关心的字段，其余保持一个「正常多头持仓」的基线。 */
    private static final class C {
        private String instId = "BTC-USDT-SWAP";
        private boolean longSide = true;
        private double markPx = 100d;
        private double liqPx = 80d;
        private boolean hasStop = true;
        private double stopPx = 95d;
        private double leverage = 10d;
        private double notionalUsd = 1_000d;
        private double marginUsd = 100d;
        private double unrealizedPnlPct = -1d;
        private long openedAtMs = NOW - 3_600_000L;
        private double maxHoldHours = 48d;
        private double mmr = 0.005d;
        private CoinProfile profile = profile(1.0d);
        private double er4h = 0.5d;
        private double er30m = 0.5d;
        private Double fundingRate = 0.0001d;
        private Long nextFundingTimeMs = NOW + 3_600_000L;
        private long lastKlineTsMs = NOW - 60_000L;
        private long expectedIntervalMs = 60_000L;
        private Double spreadNowBps = 5d;
        private String dataQuality = DataQuality.GOOD;
        private Long markTsMs = null;
        private boolean protectionKnown = true;
        private Double fundingCumulativeHeadwind = null;
        private boolean fundingHistoryKnown = false;

        private CoinContext build() {
            return new CoinContext(instId, longSide, markPx, liqPx, hasStop, stopPx, leverage, notionalUsd,
                    marginUsd, unrealizedPnlPct, openedAtMs, maxHoldHours, mmr, profile, er4h, er30m, fundingRate,
                    nextFundingTimeMs, lastKlineTsMs, expectedIntervalMs, spreadNowBps, dataQuality, NOW,
                    markTsMs == null ? 0L : markTsMs, protectionKnown, fundingCumulativeHeadwind, fundingHistoryKnown);
        }
    }

    private static RuleResult rule(List<RuleResult> results, String ruleId) {
        return results.stream().filter(r -> r.ruleId().equals(ruleId)).findFirst()
                .orElseThrow(() -> new AssertionError("规则缺失: " + ruleId));
    }

    private static RuleResult coinRule(C ctx, String ruleId) {
        return rule(CoinHealthRules.evaluate(ctx.build()), ruleId);
    }

    @Test
    @DisplayName("同一个距强平距离：低波动币安全、高波动币危险")
    void sameDistanceDifferentVerdictByVolatility() {
        C calm = new C();
        calm.liqPx = 89d;
        calm.profile = profile(0.8d);
        RuleResult safe = coinRule(calm, HealthRules.POS_LIQ_PROXIMITY);

        C wild = new C();
        wild.liqPx = 89d;
        wild.profile = profile(3.0d);
        RuleResult danger = coinRule(wild, HealthRules.POS_LIQ_PROXIMITY);

        assertThat(safe.level()).isEqualTo(HealthLevel.OK);
        assertThat(danger.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(danger.pValue()).isGreaterThan(CoinHealthRules.P_CRITICAL);
        assertThat(danger.blocking()).isTrue();
    }

    @Test
    @DisplayName("硬底线不看波动：距离低于 2×mmr×杠杆即 CRITICAL")
    void hardFloorIgnoresVolatility() {
        C ctx = new C();
        ctx.liqPx = 96d;
        ctx.profile = profile(0.5d);
        RuleResult r = coinRule(ctx, HealthRules.POS_LIQ_PROXIMITY);

        assertThat(r.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(r.blocking()).isTrue();
        assertThat(r.pValue()).isLessThan(CoinHealthRules.P_CRITICAL);
    }

    @Test
    @DisplayName("波动率缺失时只能 UNKNOWN，绝不能凭旧数据报 CRITICAL")
    void missingVolatilityYieldsUnknown() {
        C ctx = new C();
        ctx.liqPx = 85d;
        ctx.profile = null;
        RuleResult r = coinRule(ctx, HealthRules.POS_LIQ_PROXIMITY);

        assertThat(r.level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(r.blocking()).isFalse();
    }

    @Test
    @DisplayName("行情滞后按自身间隔判定，且只报 UNKNOWN")
    void stalePriceYieldsUnknown() {
        C ctx = new C();
        ctx.lastKlineTsMs = NOW - 3_600_000L;
        RuleResult r = coinRule(ctx, HealthRules.POS_PRICE_STALE);

        assertThat(r.level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(r.blocking()).isFalse();
    }

    @Test
    @DisplayName("冷门币十分钟一根不算滞后，热门币就滞后")
    void stalenessIsRelativeToOwnCadence() {
        C slowCoin = new C();
        slowCoin.lastKlineTsMs = NOW - 600_000L;
        slowCoin.expectedIntervalMs = 240_000L;
        assertThat(coinRule(slowCoin, HealthRules.POS_PRICE_STALE).level()).isEqualTo(HealthLevel.OK);

        C fastCoin = new C();
        fastCoin.lastKlineTsMs = NOW - 600_000L;
        fastCoin.expectedIntervalMs = 60_000L;
        assertThat(coinRule(fastCoin, HealthRules.POS_PRICE_STALE).level()).isEqualTo(HealthLevel.UNKNOWN);
    }

    @Test
    @DisplayName("浮亏按该币自身波动折算：同样的亏损百分比，结论不同")
    void marginErosionScalesByOwnVolatility() {
        C calm = new C();
        calm.unrealizedPnlPct = -8d;
        calm.profile = profile(0.4d);
        RuleResult calmRule = coinRule(calm, HealthRules.POS_MARGIN_EROSION);

        C wild = new C();
        wild.unrealizedPnlPct = -8d;
        wild.profile = profile(3.0d);
        RuleResult wildRule = coinRule(wild, HealthRules.POS_MARGIN_EROSION);

        // 同样 −8%：0.4% 波动的币是 20 个标准差，3% 波动的币只有 2.7 个。
        assertThat(calmRule.level()).isEqualTo(HealthLevel.WARN);
        assertThat(wildRule.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(calmRule.kValue()).isGreaterThan(wildRule.kValue());
    }

    @Test
    @DisplayName("浮盈不做浮亏侵蚀判断")
    void profitIsNotErosion() {
        C ctx = new C();
        ctx.unrealizedPnlPct = 6d;
        ctx.profile = profile(0.4d);
        assertThat(coinRule(ctx, HealthRules.POS_MARGIN_EROSION).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("点差同时超过中位数两倍与历史 p99 才报流动性恶化")
    void liquidityDegradeNeedsBothConditions() {
        C ctx = new C();
        ctx.spreadNowBps = 50d;
        ctx.profile = profile(1.0d).withLiquidity(10d, 30d, 1.0d, 5d);
        assertThat(coinRule(ctx, HealthRules.POS_LIQUIDITY_DEGRADE).level()).isEqualTo(HealthLevel.WARN);

        C wide = new C();
        wide.spreadNowBps = 50d;
        wide.profile = profile(1.0d).withLiquidity(10d, 90d, 1.0d, 5d);
        assertThat(coinRule(wide, HealthRules.POS_LIQUIDITY_DEGRADE).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("资金费要同时满足：折年化够高、处于自身高位、即将结算")
    void fundingBleedNeedsAllThreeConditions() {
        C ctx = new C();
        ctx.fundingRate = 0.001d;
        ctx.nextFundingTimeMs = NOW + 600_000L;
        ctx.profile = profile(1.0d, 0.0005d);
        assertThat(coinRule(ctx, HealthRules.POS_FUNDING_BLEED).level()).isEqualTo(HealthLevel.WATCH);

        C farFromSettle = new C();
        farFromSettle.fundingRate = 0.001d;
        farFromSettle.nextFundingTimeMs = NOW + 7_200_000L;
        farFromSettle.profile = profile(1.0d, 0.0005d);
        assertThat(coinRule(farFromSettle, HealthRules.POS_FUNDING_BLEED).level()).isEqualTo(HealthLevel.OK);

        C normalRate = new C();
        normalRate.fundingRate = 0.001d;
        normalRate.nextFundingTimeMs = NOW + 600_000L;
        normalRate.profile = profile(1.0d, 0.002d);
        assertThat(coinRule(normalRate, HealthRules.POS_FUNDING_BLEED).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("八项规则全部产出结果，缺数据也是结果而不是省略")
    void alwaysEmitsEveryRule() {
        C ctx = new C();
        ctx.profile = null;
        ctx.fundingRate = null;
        ctx.spreadNowBps = null;
        List<RuleResult> results = CoinHealthRules.evaluate(ctx.build());

        assertThat(results).hasSize(8);
        assertThat(results).extracting(RuleResult::ruleId)
                .containsExactly(HealthRules.POS_PRICE_STALE, HealthRules.POS_LIQ_PROXIMITY,
                        HealthRules.POS_STOP_PROXIMITY, HealthRules.POS_MARGIN_EROSION,
                        HealthRules.POS_HOLD_TIMEOUT, HealthRules.POS_FUNDING_BLEED,
                        HealthRules.POS_LIQUIDITY_DEGRADE, HealthRules.POS_NO_PROTECTION);
    }

    @Test
    @DisplayName("没有止损的裸仓单独报出来，而不是被「距止损」规则沉默掉")
    void bareExposureIsReported() {
        C ctx = new C();
        ctx.hasStop = false;
        ctx.stopPx = 0d;
        ctx.liqPx = 20d;
        RuleResult result = coinRule(ctx, HealthRules.POS_NO_PROTECTION);

        assertThat(result.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(result.message()).contains("没有止损价");
        // 止损看不到时必须同时让「距止损」说得清楚，而不是静默 OK
        RuleResult stop = coinRule(ctx, HealthRules.POS_STOP_PROXIMITY);
        assertThat(stop.level()).isEqualTo(HealthLevel.OK);

        ctx.hasStop = true;
        ctx.stopPx = 95d;
        assertThat(coinRule(ctx, HealthRules.POS_NO_PROTECTION).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("标记价新鲜时不再因为 K 线旧而报行情陈旧")
    void freshMarkPriceOverridesStaleKline() {
        C ctx = new C();
        ctx.lastKlineTsMs = NOW - 10L * 60_000L;
        ctx.markTsMs = NOW - 5_000L;
        RuleResult result = coinRule(ctx, HealthRules.POS_PRICE_STALE);
        assertThat(result.level()).isEqualTo(HealthLevel.OK);
        assertThat(result.metric()).containsEntry("tsSource", "mark");
    }

    @Test
    @DisplayName("缺少开仓时间或计划持有时长时报 UNKNOWN，绝不默认未超时")
    void missingHoldMetadataYieldsUnknown() {
        C ctx = new C();
        ctx.openedAtMs = 0L;
        assertThat(coinRule(ctx, HealthRules.POS_HOLD_TIMEOUT).level()).isEqualTo(HealthLevel.UNKNOWN);
        ctx.openedAtMs = NOW - 3_600_000L;
        ctx.maxHoldHours = 0d;
        assertThat(coinRule(ctx, HealthRules.POS_HOLD_TIMEOUT).level()).isEqualTo(HealthLevel.UNKNOWN);
    }

    @Test
    @DisplayName("止损保护未核实时报 UNKNOWN；确认无止损时距止损不适用且裸仓单独告警")
    void unverifiedProtectionIsUnknownNotBareExposure() {
        C ctx = new C();
        ctx.hasStop = false;
        ctx.stopPx = 0d;
        ctx.protectionKnown = false;
        assertThat(coinRule(ctx, HealthRules.POS_STOP_PROXIMITY).level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(coinRule(ctx, HealthRules.POS_NO_PROTECTION).level()).isEqualTo(HealthLevel.UNKNOWN);

        ctx.protectionKnown = true;
        RuleResult stop = coinRule(ctx, HealthRules.POS_STOP_PROXIMITY);
        assertThat(stop.level()).isEqualTo(HealthLevel.OK);
        assertThat(stop.metric()).containsEntry("applicable", false);
        assertThat(coinRule(ctx, HealthRules.POS_NO_PROTECTION).level()).isEqualTo(HealthLevel.WATCH);
    }

    @Test
    @DisplayName("止损价位于强平价之外时，强平先触发，直接 CRITICAL")
    void stopBehindLiquidationIsCritical() {
        C ctx = new C();
        ctx.markPx = 100d;
        ctx.liqPx = 80d;
        ctx.stopPx = 75d;
        RuleResult result = coinRule(ctx, HealthRules.POS_STOP_PROXIMITY);
        assertThat(result.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(result.message()).contains("强平");
    }

    @Test
    @DisplayName("盘口深度不足或退出冲击过高都会触发流动性告警")
    void thinDepthOrHighExitImpactTriggersLiquidityWarn() {
        C ctx = new C();
        ctx.profile = profile(1.0d).withLiquidity(10d, 30d, 0.2d, 5.0d);
        RuleResult thin = coinRule(ctx, HealthRules.POS_LIQUIDITY_DEGRADE);
        assertThat(thin.level()).isEqualTo(HealthLevel.WARN);
        assertThat(thin.message()).contains("深度比");

        ctx.profile = profile(1.0d).withLiquidity(10d, 30d, 1.0d, 80.0d);
        RuleResult impact = coinRule(ctx, HealthRules.POS_LIQUIDITY_DEGRADE);
        assertThat(impact.level()).isEqualTo(HealthLevel.WARN);
        assertThat(impact.message()).contains("退出冲击");
    }

    @Test
    @DisplayName("持仓期内累计不利资金费达到保证金 1% 即告警，顺风资金费不告警")
    void cumulativeFundingBleedTriggersWatch() {
        C ctx = new C();
        ctx.fundingRate = 0.0001d;
        ctx.fundingHistoryKnown = true;
        ctx.fundingCumulativeHeadwind = 0.0015d;
        RuleResult result = coinRule(ctx, HealthRules.POS_FUNDING_BLEED);
        assertThat(result.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(result.message()).contains("累计净支出");

        ctx.fundingCumulativeHeadwind = -0.002d;
        assertThat(coinRule(ctx, HealthRules.POS_FUNDING_BLEED).level()).isEqualTo(HealthLevel.OK);
    }
}
