package com.okexalpha.strategy.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A3/A1/A4 的执行假设：整手取整、档位 MMR、按币分摊权益。 */
class EngineExecutionAssumptionsTest {

    private static StrategyParams params(double margin) {
        return new StrategyParams(StrategyParams.LONG, margin, 5, 5, 2.5d, 1.0d, 2.0d, 25.0d, 48,
                0d, 0d, 0d, 0d, 1_000d);
    }

    /** 单边上涨序列：首仓开后一路接近止盈，卡片式收益便于断言数量与成交。 */
    private static List<PriceBar> risingBars(int n, double from, double stepPct) {
        List<PriceBar> bars = new ArrayList<>(n);
        long ts = 1_800_000_000_000L;
        double px = from;
        for (int i = 0; i < n; i++) {
            double open = px;
            double close = px * (1d + stepPct / 100d);
            bars.add(new PriceBar(ts, open, Math.max(open, close), Math.min(open, close), close));
            px = close;
            ts += PriceBar.ONE_MINUTE;
        }
        return bars;
    }

    @Test
    @DisplayName("有合约规格时数量按面值整手取整：每笔 qty 都是 ctVal × 整数张")
    void qtyRoundsToWholeContracts() {
        ContractSpec btc = new ContractSpec(0.01d, 1d, 1d);
        BacktestOutcome out = MartingaleBacktester.run(risingBars(60, 100d, 0.2d), params(100d),
                EngineConfig.standard().withContract(btc));

        assertThat(out.trades()).isNotEmpty();
        for (BacktestTrade trade : out.trades()) {
            double contracts = trade.qty() / btc.ctVal();
            assertThat(contracts).isCloseTo(Math.rint(contracts), org.assertj.core.data.Offset.offset(1e-6));
            assertThat(contracts).isGreaterThanOrEqualTo(1d);
        }
    }

    @Test
    @DisplayName("首层名义买不到最小一张时干脆不开仓（不再出现 0.001U 的幽灵成交）")
    void skipsEntryWhenBelowMinContracts() {
        // 1000 张起，而 500U 目标名义只够 500 张（价格 100、面值 0.01）
        ContractSpec tooBig = new ContractSpec(0.01d, 1d, 1_000d);
        BacktestOutcome out = MartingaleBacktester.run(risingBars(60, 100d, 0.2d), params(100d),
                EngineConfig.standard().withContract(tooBig));

        assertThat(out.trades()).isEmpty();
        assertThat(out.metrics().trades()).isZero();
    }

    @Test
    @DisplayName("档位表按张数取 MMR：超过区间用兜底值，命中档位用档位值，超最高档用最高档")
    void marginTierPicksByContracts() {
        EngineConfig cfg = EngineConfig.standard()
                .withMaintenanceMarginRate(0.005d)
                .withMarginTiers(List.of(
                        new MarginTier(0d, 100d, 0.004d),
                        new MarginTier(101d, 1_000d, 0.01d),
                        new MarginTier(1_001d, 0d, 0.02d)));

        assertThat(cfg.mmrFor(50d)).isEqualTo(0.004d);
        assertThat(cfg.mmrFor(101d)).isEqualTo(0.01d);
        assertThat(cfg.mmrFor(5_000d)).isEqualTo(0.02d);
        // 空档位表：回退兜底值
        assertThat(EngineConfig.standard().mmrFor(500d)).isEqualTo(EngineConfig.DEFAULT_MMR);
    }

    @Test
    @DisplayName("按币分摊权益：只改 accountCapitalUsd，不动其它策略参数；非正数直接拒绝")
    void withAccountCapitalSplitsBudget() {
        StrategyParams base = params(100d);
        StrategyParams split = base.withAccountCapital(12.5d);

        assertThat(split.accountCapitalUsd()).isEqualTo(12.5d);
        assertThat(split.initialMarginUsd()).isEqualTo(base.initialMarginUsd());
        assertThat(split.key()).isEqualTo(base.key());
        assertThatThrownBy(() -> base.withAccountCapital(0d)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A1 资金费来源可查：有真实结算点就标真实，没有则明确标合成回退")
    void fundingProvenanceIsVisible() {
        List<PriceBar> bars = risingBars(60, 100d, 0.2d);
        long from = bars.get(0).tsMs();
        List<FundingPoint> real = List.of(
                new FundingPoint(from + 3L * PriceBar.ONE_MINUTE, 0.0001d),
                new FundingPoint(from + 40L * PriceBar.ONE_MINUTE, -0.0002d),
                // 窗口之外的结算点不该被算进本段的结算次数
                new FundingPoint(from + 100L * PriceBar.ONE_MINUTE, 0.05d));

        BacktestOutcome withReal = MartingaleBacktester.run(bars, params(100d),
                EngineConfig.standard().withFundings(real));
        assertThat(withReal.metrics().syntheticFunding()).isFalse();
        assertThat(withReal.metrics().fundingPoints()).isEqualTo(2);

        BacktestOutcome synthetic = MartingaleBacktester.run(bars, params(100d), EngineConfig.standard());
        assertThat(synthetic.metrics().syntheticFunding()).isTrue();
        assertThat(synthetic.metrics().fundingPoints()).isZero();
    }

    @Test
    @DisplayName("分摊后的权益会真的卡住加仓层数（同一序列，预算小的层数更少）")
    void smallerBudgetCapsLayers() {
        List<PriceBar> falling = new ArrayList<>();
        long ts = 1_800_000_000_000L;
        double px = 100d;
        for (int i = 0; i < 120; i++) {
            double open = px;
            double close = px * 0.997d;
            falling.add(new PriceBar(ts, open, Math.max(open, close), Math.min(open, close), close));
            px = close;
            ts += PriceBar.ONE_MINUTE;
        }
        EngineConfig cfg = EngineConfig.standard().withContract(new ContractSpec(0.01d, 1d, 1d));
        BacktestOutcome rich = MartingaleBacktester.run(falling, params(100d).withAccountCapital(10_000d), cfg);
        BacktestOutcome poor = MartingaleBacktester.run(falling, params(100d).withAccountCapital(120d), cfg);

        int richLayers = rich.trades().stream().mapToInt(BacktestTrade::layers).max().orElse(0);
        int poorLayers = poor.trades().stream().mapToInt(BacktestTrade::layers).max().orElse(0);
        assertThat(richLayers).isGreaterThan(poorLayers);
    }
}
