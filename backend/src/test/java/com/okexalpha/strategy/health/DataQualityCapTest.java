package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 防误杀第一闸的验收：数据不干净时不许报 CRITICAL。
 * 这条不变量的实现位置是 {@link RuleResult#of}，所以任何新规则都绕不过它。
 */
class DataQualityCapTest {

    @Test
    @DisplayName("UNAVAILABLE 把任何级别压成 UNKNOWN")
    void unavailableCapsToUnknown() {
        assertThat(DataQuality.capLevel(HealthLevel.CRITICAL, DataQuality.UNAVAILABLE)).isEqualTo(HealthLevel.UNKNOWN);
    }

    @Test
    @DisplayName("PARTIAL / CONFLICT 最高只能到 WARN，DELAYED 最高到 WATCH")
    void degradedQualityCapsLevel() {
        assertThat(DataQuality.capLevel(HealthLevel.CRITICAL, DataQuality.PARTIAL)).isEqualTo(HealthLevel.WARN);
        assertThat(DataQuality.capLevel(HealthLevel.CRITICAL, DataQuality.CONFLICT)).isEqualTo(HealthLevel.WARN);
        assertThat(DataQuality.capLevel(HealthLevel.CRITICAL, DataQuality.DELAYED)).isEqualTo(HealthLevel.WATCH);
        assertThat(DataQuality.capLevel(HealthLevel.CRITICAL, DataQuality.GOOD)).isEqualTo(HealthLevel.CRITICAL);
    }

    @Test
    @DisplayName("只有 GOOD 数据 + CRITICAL + 规则声明 blocking 才允许阻断交易")
    void blockingRequiresAllThree() {
        RuleResult good = RuleResult.of(HealthRules.POS_LIQ_PROXIMITY, HealthObjectKind.COIN, "BTC-USDT-SWAP",
                HealthLevel.CRITICAL, DataQuality.GOOD, 3d, 0.06d, "x", Map.of());
        assertThat(good.blocking()).isTrue();

        RuleResult degraded = RuleResult.of(HealthRules.POS_LIQ_PROXIMITY, HealthObjectKind.COIN, "BTC-USDT-SWAP",
                HealthLevel.CRITICAL, DataQuality.PARTIAL, 3d, 0.06d, "x", Map.of());
        assertThat(degraded.level()).isEqualTo(HealthLevel.WARN);
        assertThat(degraded.blocking()).isFalse();

        RuleResult nonBlockingRule = RuleResult.of(HealthRules.POS_STOP_PROXIMITY, HealthObjectKind.COIN,
                "BTC-USDT-SWAP", HealthLevel.CRITICAL, DataQuality.GOOD, 3d, 0.9d, "x", Map.of());
        assertThat(nonBlockingRule.blocking()).isFalse();
    }

    @Test
    @DisplayName("证据里允许出现 null——「这里没有值」本身就是要说明的事")
    void metricAllowsNullValues() {
        RuleResult r = RuleResult.ok(HealthRules.POS_STOP_PROXIMITY, HealthObjectKind.COIN, "BTC-USDT-SWAP", "x",
                RuleResult.map("stopPx", null, "hasStop", false));
        assertThat(r.metric()).containsEntry("stopPx", null);
    }

    @Test
    @DisplayName("规则元数据齐全：每条规则都有标题与说明，供前端直接展示")
    void everyRuleHasMetadata() {
        List<HealthRule> all = HealthRules.all();
        assertThat(all).isNotEmpty();
        assertThat(all).allSatisfy(rule -> {
            assertThat(rule.id()).isNotBlank();
            assertThat(rule.title()).isNotBlank();
            assertThat(rule.description()).isNotBlank();
            assertThat(HealthAction.rank(rule.defaultAction())).isGreaterThanOrEqualTo(0);
        });
    }
}
