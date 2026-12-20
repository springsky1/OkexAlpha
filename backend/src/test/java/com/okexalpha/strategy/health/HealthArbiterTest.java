package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 仲裁器的验收。这里每一项都对应一次真实的误杀场景，不是纸面推演：
 * 单轮抖动就平仓、重启后计数归零、pin 变成永久静音、单条规则独自判死。
 */
class HealthArbiterTest {

    private static final long NOW = 1_700_000_000_000L;

    private static RuleResult critical(String ruleId, String objectId) {
        return RuleResult.of(ruleId, HealthObjectKind.COIN, objectId, HealthLevel.CRITICAL, DataQuality.GOOD, 4d, 0.08d,
                "距强平过近", Map.of());
    }

    private static RuleResult ok(String ruleId, String objectId) {
        return RuleResult.ok(ruleId, HealthObjectKind.COIN, objectId, "正常", Map.of());
    }

    /** 连续跑 n 轮同一条规则，返回最后一轮的仲裁结果。 */
    private static HealthArbiter.Decision run(String ruleId, int rounds) {
        com.okexalpha.domain.HealthStateRow prev = null;
        HealthArbiter.Decision last = null;
        for (int i = 0; i < rounds; i++) {
            last = HealthArbiter.decide(prev, critical(ruleId, "BTC-USDT-SWAP"), NOW);
            prev = last.state();
        }
        return last;
    }

    @Test
    @DisplayName("强平临近属于 immediate：首轮直接 CRITICAL 并阻断")
    void firstRoundCapsAtWatch() {
        HealthArbiter.Decision d = HealthArbiter.decide(null, critical(HealthRules.POS_LIQ_PROXIMITY, "BTC"), NOW);

        assertThat(d.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(d.blocking()).isTrue();
        assertThat(d.state().confirmationCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("非 immediate 规则连续 3 轮升 WARN，连续 6 轮才允许 CRITICAL")
    void escalationIsGraduated() {
        assertThat(run(HealthRules.POS_MARGIN_EROSION, 3).level()).isEqualTo(HealthLevel.WARN);
        assertThat(run(HealthRules.POS_MARGIN_EROSION, 5).level()).isEqualTo(HealthLevel.WARN);
        HealthArbiter.Decision sixth = run(HealthRules.POS_MARGIN_EROSION, 6);
        assertThat(sixth.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(sixth.blocking()).isTrue();
    }

    @Test
    @DisplayName("降级要连续两轮确认：风险在阈值附近抖动时不会闪烁")
    void releaseNeedsHysteresis() {
        com.okexalpha.domain.HealthStateRow state = run(HealthRules.POS_MARGIN_EROSION, 6).state();
        assertThat(state.level()).isEqualTo(HealthLevel.CRITICAL);

        HealthArbiter.Decision first = HealthArbiter.decide(state, ok(HealthRules.POS_MARGIN_EROSION, "BTC"), NOW);
        assertThat(first.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(first.state().releaseCount()).isEqualTo(1);

        HealthArbiter.Decision second = HealthArbiter.decide(first.state(), ok(HealthRules.POS_MARGIN_EROSION, "BTC"),
                NOW);
        assertThat(second.level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("人工 pin 有效期内最多 WATCH，且不改变计数")
    void pinSuppressesButKeepsEvidence() {
        com.okexalpha.domain.HealthStateRow pinned = new com.okexalpha.domain.HealthStateRow(
                HealthObjectKind.COIN, "BTC-USDT-SWAP", HealthRules.POS_LIQ_PROXIMITY, HealthLevel.CRITICAL,
                HealthLevel.CRITICAL, 6, 0, null,
                java.time.OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(NOW + 3_600_000L),
                        java.time.ZoneOffset.UTC),
                "operator", null, "{}", null);

        HealthArbiter.Decision d = HealthArbiter.decide(pinned, critical(HealthRules.POS_LIQ_PROXIMITY, "BTC"), NOW);
        assertThat(d.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(d.blocking()).isFalse();
        assertThat(d.state().confirmationCount()).isEqualTo(7);
    }

    @Test
    @DisplayName("pin 过期后自动恢复原判级，不会变成永久静音")
    void expiredPinRestores() {
        com.okexalpha.domain.HealthStateRow expired = new com.okexalpha.domain.HealthStateRow(
                HealthObjectKind.COIN, "BTC-USDT-SWAP", HealthRules.POS_LIQ_PROXIMITY, HealthLevel.CRITICAL,
                HealthLevel.CRITICAL, 6, 0, null,
                java.time.OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(NOW - 1_000L),
                        java.time.ZoneOffset.UTC),
                "operator", null, "{}", null);

        assertThat(HealthArbiter.decide(expired, critical(HealthRules.POS_LIQ_PROXIMITY, "BTC"), NOW).level())
                .isEqualTo(HealthLevel.CRITICAL);
    }

    @Test
    @DisplayName("逻辑矛盾类规则走例外通道：首轮就是 CRITICAL，不等待确认")
    void immediateRulesSkipConfirmation() {
        RuleResult raw = new RuleResult(HealthRules.DCA_UNPROTECTED, HealthObjectKind.BOT, "algo-1",
                HealthLevel.CRITICAL, DataQuality.GOOD, true, Double.NaN, Double.NaN, "强平先于止损", Map.of());
        HealthArbiter.Decision d = HealthArbiter.decide(null, raw, NOW);

        assertThat(d.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(d.blocking()).isTrue();
    }

    @Test
    @DisplayName("单维度 CRITICAL 降为 WARN；两个维度同时报才保留 CRITICAL")
    void singleDimensionCriticalIsDowngraded() {
        List<RuleResult> single = List.of(critical(HealthRules.POS_MARGIN_EROSION, "BTC"),
                ok(HealthRules.POS_HOLD_TIMEOUT, "BTC"));
        List<RuleResult> gated = HealthArbiter.applyDimensionGate(single);
        assertThat(gated.get(0).level()).isEqualTo(HealthLevel.WARN);
        assertThat(gated.get(0).blocking()).isFalse();

        // 强平距离与浮亏侵蚀同属 MARGIN 维度，不能算「两个独立维度」——
        // 它们本来就是同一件事的两个侧面，同时报只说明保证金这一个维度紧张。
        List<RuleResult> sameDimension = List.of(critical(HealthRules.POS_MARGIN_EROSION, "BTC"),
                critical(HealthRules.POS_FUNDING_BLEED, "BTC"));
        assertThat(HealthArbiter.applyDimensionGate(sameDimension).get(0).level()).isEqualTo(HealthLevel.WARN);

        List<RuleResult> two = List.of(critical(HealthRules.POS_MARGIN_EROSION, "BTC"),
                critical(HealthRules.POS_LIQUIDITY_DEGRADE, "BTC"));
        assertThat(HealthArbiter.applyDimensionGate(two).get(0).level()).isEqualTo(HealthLevel.CRITICAL);
    }

    @Test
    @DisplayName("例外通道的规则不受单维度闸约束")
    void immediateRuleSurvivesDimensionGate() {
        RuleResult unprotected = new RuleResult(HealthRules.DCA_UNPROTECTED, HealthObjectKind.BOT, "algo-1",
                HealthLevel.CRITICAL, DataQuality.GOOD, true, Double.NaN, Double.NaN, "强平先于止损", Map.of());
        List<RuleResult> gated = HealthArbiter.applyDimensionGate(List.of(unprotected));

        assertThat(gated.get(0).level()).isEqualTo(HealthLevel.CRITICAL);
    }

    @Test
    @DisplayName("只有 blocking 的 CRITICAL 才阻断；WATCH 与 UNKNOWN 都不阻断")
    void onlyBlockingCriticalBlocks() {
        assertThat(HealthArbiter.blocks(List.of(critical(HealthRules.POS_LIQ_PROXIMITY, "BTC")))).isTrue();
        assertThat(HealthArbiter.blocks(List.of(ok(HealthRules.POS_LIQ_PROXIMITY, "BTC")))).isFalse();
        assertThat(HealthArbiter.blocks(List.of(RuleResult.unknown(HealthRules.POS_LIQ_PROXIMITY,
                HealthObjectKind.COIN, "BTC", "无数据", Map.of())))).isFalse();
    }

    @Test
    @DisplayName("对象汇总取最严重的一条，UNKNOWN 不会盖过真实风险")
    void aggregateKeepsWorst() {
        assertThat(HealthArbiter.aggregateLevel(List.of(ok(HealthRules.POS_LIQ_PROXIMITY, "BTC"),
                critical(HealthRules.POS_MARGIN_EROSION, "BTC")))).isEqualTo(HealthLevel.CRITICAL);
        assertThat(HealthArbiter.aggregateLevel(List.of(ok(HealthRules.POS_LIQ_PROXIMITY, "BTC"),
                RuleResult.unknown(HealthRules.POS_FUNDING_BLEED, HealthObjectKind.COIN, "BTC", "无数据", Map.of()))))
                .isEqualTo(HealthLevel.UNKNOWN);
    }
}
