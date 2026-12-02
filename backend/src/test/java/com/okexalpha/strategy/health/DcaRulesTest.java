package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 马丁规则的验收：重点在三条「立即判定」的正确性与保守性。
 * 这些规则一旦误报会直接停掉正常运转的机器人，代价比漏报大得多，
 * 所以每条都必须证明「只有确实矛盾时才报」。
 */
class DcaRulesTest {

    private static final long NOW = 1_700_000_000_000L;

    private static CoinProfile profile(double sigmaPct) {
        return new CoinProfile("BTC-USDT-SWAP", 1, OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                NOW - 86_400_000L, NOW, sigmaPct, 0.5d, 0.02d, 3, 1.0d, CoinProfile.VOL_NORMAL, 0.3d, 0.5d,
                5.0d, 3_600_000L, 5d, 20d, 100_000_000d, CoinProfile.TIER_A, 1.0d, 1.0d, 1.0d, 5.0d,
                null, null, 1.0d, 0.5d, 60, CoinProfile.SOURCE_SELF, false, 0.01d, 0.1d, 1d, 1d, 100d,
                CoinProfile.QUALITY_GOOD, "{}");
    }

    private static DcaBotRow ledger(String state) {
        return new DcaBotRow("algo-1", "BTC-USDT-SWAP", "contract_dca", "long", state,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"), "{}", 1, 100d, 1_000d, 1, NOW - 3_600_000L,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"), OffsetDateTime.parse("2026-01-01T00:00:00Z"), null,
                null, DcaBotRow.SOURCE_CREATE);
    }

    /**
     * 一个「合理」的多头马丁基线：5 倍杠杆、层距 1%、5 层。
     *
     * <p>杠杆必须低到「止损价低于强平价」才谈得上合理——10 倍杠杆的强平距离只有 9.5%，
     * 任何超过 9.5% 的止损都永远轮不到执行，那本身就是 DCA_UNPROTECTED 该报的错。
     * 这也顺带说明：这条规则不是纸上推演，10 倍配 20% 止损的真实配置会被它当场抓住。</p>
     */
    private static StressEngine.Plan plan(double slPct) {
        return new StressEngine.Plan("BTC-USDT-SWAP", true, 5d, 100d, 100d, 4, 0.01d, 1d, 1d, 0.05d, slPct,
                0.01d, 100d, 100d);
    }

    private static final class C {
        private DcaBotRow ledger = ledger(DcaBotRow.STATE_RUNNING);
        private StressEngine.Plan plan = plan(0.08d);
        private CoinProfile profile = profile(1.0d);
        private List<BotContext.Position> positions = List.of();
        private List<Double> fills = List.of();
        private double expectedInvestmentUsd = 500d;
        private double equityUsd = 10_000d;
        private double maxCoinBudgetFraction = 0.10d;
        private boolean stateStuck = false;
        private boolean vanished = false;
        private boolean paramsDrift = false;
        private String driftDetail = null;
        private double feeTaker = 0.0005d;
        private double mmr = 0.005d;
        private String dataQuality = DataQuality.GOOD;
        private double er4h = 0.5d;

        private BotContext build() {
            return new BotContext(ledger, plan, profile, positions, fills, expectedInvestmentUsd, equityUsd,
                    maxCoinBudgetFraction, stateStuck, vanished, paramsDrift, driftDetail, feeTaker, mmr, dataQuality,
                    er4h, NOW);
        }
    }

    private static RuleResult rule(List<RuleResult> results, String ruleId) {
        return results.stream().filter(r -> r.ruleId().equals(ruleId)).findFirst()
                .orElseThrow(() -> new AssertionError("规则缺失: " + ruleId));
    }

    private static RuleResult botRule(C ctx, String ruleId) {
        return rule(DcaRules.evaluate(ctx.build()), ruleId);
    }

    @Test
    @DisplayName("合理配置的机器人：矛盾类规则全部 OK，不会被误杀")
    void saneBotIsClean() {
        C ctx = new C();
        List<RuleResult> results = DcaRules.evaluate(ctx.build());

        assertThat(rule(results, HealthRules.DCA_UNPROTECTED).level()).isEqualTo(HealthLevel.OK);
        assertThat(rule(results, HealthRules.DCA_STOP_TOO_TIGHT).level()).isEqualTo(HealthLevel.OK);
        assertThat(rule(results, HealthRules.DCA_LADDER_TRUNCATED).level()).isEqualTo(HealthLevel.OK);
        assertThat(rule(results, HealthRules.DCA_FILL_ANOMALY).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("止损过紧到第一层就结束：立即 CRITICAL 但不阻断新开仓")
    void stopTooTightIsImmediateButNotBlocking() {
        C ctx = new C();
        ctx.plan = plan(0.005d);
        RuleResult r = botRule(ctx, HealthRules.DCA_STOP_TOO_TIGHT);

        assertThat(r.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(r.blocking()).isFalse();
        assertThat(r.quality()).isEqualTo(DataQuality.GOOD);
    }

    @Test
    @DisplayName("多头加满仓后强平先于止损：CRITICAL 且阻断（止损形同虚设）")
    void unprotectedWhenLiquidationBeatsStop() {
        C ctx = new C();
        // 50 倍杠杆 + 层距 8% × 4 层：加满仓后均价被大幅拉低，强平价追上止损价。
        ctx.plan = new StressEngine.Plan("BTC-USDT-SWAP", true, 50d, 100d, 100d, 4, 0.08d, 1d, 1d, 0.05d, 0.05d,
                0.01d, 100d, 100d);
        RuleResult r = botRule(ctx, HealthRules.DCA_UNPROTECTED);

        assertThat(r.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(r.blocking()).isTrue();
    }

    @Test
    @DisplayName("未设止损不报不一致，但要 WATCH：裸仓只剩强平这一道边界")
    void noStopIsNotUnprotectedButIsWatched() {
        C ctx = new C();
        ctx.plan = plan(0d);

        RuleResult bare = botRule(ctx, HealthRules.DCA_UNPROTECTED);
        assertThat(bare.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(bare.blocking()).isFalse();
        assertThat(bare.message()).contains("未设止损");
        assertThat(botRule(ctx, HealthRules.DCA_STOP_TOO_TIGHT).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("缺少层位计划时只能 UNKNOWN，不能猜")
    void missingPlanYieldsUnknown() {
        C ctx = new C();
        ctx.plan = null;

        assertThat(botRule(ctx, HealthRules.DCA_UNPROTECTED).level()).isEqualTo(HealthLevel.UNKNOWN);
        assertThat(botRule(ctx, HealthRules.DCA_SURVIVAL).level()).isEqualTo(HealthLevel.UNKNOWN);
    }

    @Test
    @DisplayName("成交价偏离理论层位超过 20% 才报警")
    void fillAnomalyTolerance() {
        C aligned = new C();
        aligned.fills = List.of(99.0d, 98.0d);
        assertThat(botRule(aligned, HealthRules.DCA_FILL_ANOMALY).level()).isEqualTo(HealthLevel.OK);

        // 第 2 层理论价 99；成交在 75 相对偏离 24%，超过 20% 容差。
        C off = new C();
        off.fills = List.of(75.0d);
        assertThat(botRule(off, HealthRules.DCA_FILL_ANOMALY).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("层距太密：一小时波动内能吃掉多层，报 WARN")
    void layerFitTooDense() {
        C ctx = new C();
        ctx.plan = new StressEngine.Plan("BTC-USDT-SWAP", true, 5d, 100d, 100d, 4, 0.001d, 1d, 1d, 0.05d, 0.08d,
                0.01d, 100d, 100d);
        ctx.profile = profile(1.0d);
        assertThat(botRule(ctx, HealthRules.DCA_LAYER_FIT).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("止盈盖不住成本报 WARN；盖得住不报")
    void tpFitNeedsCostCoverage() {
        C thin = new C();
        thin.plan = new StressEngine.Plan("BTC-USDT-SWAP", true, 5d, 100d, 100d, 4, 0.01d, 1d, 1d, 0.0005d, 0.08d,
                0.01d, 100d, 100d);
        assertThat(botRule(thin, HealthRules.DCA_TP_FIT).level()).isEqualTo(HealthLevel.WARN);

        C fat = new C();
        fat.plan = plan(0.08d);
        assertThat(botRule(fat, HealthRules.DCA_TP_FIT).level()).isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("投入占权益超过该币分层上限才报预算超限")
    void budgetRespectsTierCap() {
        C ok = new C();
        ok.expectedInvestmentUsd = 500d;
        ok.equityUsd = 10_000d;
        ok.maxCoinBudgetFraction = 0.10d;
        assertThat(botRule(ok, HealthRules.DCA_BUDGET).level()).isEqualTo(HealthLevel.OK);

        C over = new C();
        over.expectedInvestmentUsd = 3_000d;
        over.equityUsd = 10_000d;
        over.maxCoinBudgetFraction = 0.10d;
        assertThat(botRule(over, HealthRules.DCA_BUDGET).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("孤儿仓位：有仓无账本才报")
    void orphanNeedsPositionWithoutLedger() {
        BotContext.Position pos = new BotContext.Position("BTC-USDT-SWAP", true, 100d, 100d, 80d, 10d, 1_000d, 10d);

        C withLedger = new C();
        withLedger.positions = List.of(pos);
        assertThat(botRule(withLedger, HealthRules.DCA_ORPHAN).level()).isEqualTo(HealthLevel.OK);

        C orphan = new C();
        orphan.ledger = null;
        orphan.positions = List.of(pos);
        assertThat(botRule(orphan, HealthRules.DCA_ORPHAN).level()).isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("十二项规则全部产出结果")
    void alwaysEmitsEveryRule() {
        C ctx = new C();
        List<RuleResult> results = DcaRules.evaluate(ctx.build());

        assertThat(results).hasSize(12);
    }
}