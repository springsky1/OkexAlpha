package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 系统层规则的验收：重点是「看不清」不能被说成「很危险」。 */
class SystemRulesTest {

    private static final long NOW = 1_700_000_000_000L;

    private static SystemRules.SystemContext ctx(double lagRatio, long mTotal, long mFail, long tTotal, long tFail,
            long schedulerLagMs, double util) {
        return new SystemRules.SystemContext(lagRatio, mTotal, mFail, tTotal, tFail, 0L, schedulerLagMs, 60_000L, util,
                20d, 60d, DataQuality.GOOD, NOW);
    }

    private static RuleResult rule(List<RuleResult> results, String ruleId) {
        return results.stream().filter(r -> r.ruleId().equals(ruleId)).findFirst()
                .orElseThrow(() -> new AssertionError("规则缺失: " + ruleId));
    }

    @Test
    @DisplayName("行情滞后只降可信度，绝不阻断交易")
    void marketLagNeverBlocks() {
        RuleResult r = rule(SystemRules.evaluate(ctx(5d, 100, 0, 100, 0, 60_000L, 30d)),
                HealthRules.MARKET_DATA_FRESH);
        assertThat(r.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(r.blocking()).isFalse();
        assertThat(r.quality()).isEqualTo(DataQuality.DELAYED);
    }

    @Test
    @DisplayName("行情类接口失败到一半也不阻断；交易类失败两成才阻断")
    void apiErrorRateSplitsEndpointGroups() {
        RuleResult marketOnly = rule(SystemRules.evaluate(ctx(1d, 100, 80, 100, 0, 60_000L, 30d)),
                HealthRules.API_ERROR_RATE);
        assertThat(marketOnly.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(marketOnly.blocking()).isFalse();

        RuleResult tradeBroken = rule(SystemRules.evaluate(ctx(1d, 100, 0, 100, 30, 60_000L, 30d)),
                HealthRules.API_ERROR_RATE);
        assertThat(tradeBroken.level()).isEqualTo(HealthLevel.WARN);
        assertThat(tradeBroken.blocking()).isFalse();
    }

    @Test
    @DisplayName("体检停摆三个周期以上才报警——停摆的体检看起来最正常")
    void schedulerStallIsDetected() {
        assertThat(rule(SystemRules.evaluate(ctx(1d, 10, 0, 10, 0, 120_000L, 30d)),
                HealthRules.SHADOW_SCHEDULER).level()).isEqualTo(HealthLevel.OK);
        assertThat(rule(SystemRules.evaluate(ctx(1d, 10, 0, 10, 0, 600_000L, 30d)),
                HealthRules.SHADOW_SCHEDULER).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("利用率只作展示，永不阻断")
    void utilizationIsAdvisory() {
        RuleResult high = rule(SystemRules.evaluate(ctx(1d, 10, 0, 10, 0, 60_000L, 90d)), HealthRules.UTILIZATION);
        assertThat(high.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(high.blocking()).isFalse();
    }

    @Test
    @DisplayName("四条系统规则全部产出结果")
    void alwaysEmitsEveryRule() {
        List<RuleResult> results = SystemRules.evaluate(ctx(1d, 10, 0, 10, 0, 60_000L, 30d));
        assertThat(results).hasSize(4);
    }
}
