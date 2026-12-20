package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 组合层规则：单币都不超限、合起来仍然致命的那种风险，只有这一层看得见。 */
class PortfolioRulesTest {

    @Test
    @DisplayName("单币敞口按流动性分层给上限：A 10%、B 5%、C 2%")
    void exposureCapByTier() {
        assertThat(PortfolioRules.exposureCap("A")).isEqualTo(0.10d);
        assertThat(PortfolioRules.exposureCap("B")).isEqualTo(0.05d);
        assertThat(PortfolioRules.exposureCap("C")).isEqualTo(0.02d);
        assertThat(PortfolioRules.exposureCap(null)).isEqualTo(0.02d);
    }

    @Test
    @DisplayName("敞口超过上限 1.5 倍才 WARN，刚越线只 WATCH")
    void exposureLevelsAreGraduated() {
        PortfolioRules.CoinExposure within = new PortfolioRules.CoinExposure("BTC-USDT-SWAP", 500d, 200d, "A");
        assertThat(PortfolioRules.coinExposure(List.of(within), 10_000d, Map.of()).get(0).level())
                .isEqualTo(HealthLevel.OK);

        PortfolioRules.CoinExposure slight = new PortfolioRules.CoinExposure("BTC-USDT-SWAP", 900d, 200d, "A");
        assertThat(PortfolioRules.coinExposure(List.of(slight), 10_000d, Map.of()).get(0).level())
                .isEqualTo(HealthLevel.WATCH);

        PortfolioRules.CoinExposure heavy = new PortfolioRules.CoinExposure("BTC-USDT-SWAP", 1_800d, 200d, "A");
        assertThat(PortfolioRules.coinExposure(List.of(heavy), 10_000d, Map.of()).get(0).level())
                .isEqualTo(HealthLevel.WARN);
    }

    @Test
    @DisplayName("敞口必须按已成交名义算，不能按计划上限算")
    void exposureUsesFilledNotional() {
        PortfolioRules.CoinExposure e = new PortfolioRules.CoinExposure("BTC-USDT-SWAP", 300d, 200d, "A");
        assertThat(e.totalNotionalUsd()).isEqualTo(500d);
        assertThat(PortfolioRules.coinExposure(List.of(e), 10_000d, Map.of()).get(0).level())
                .isEqualTo(HealthLevel.OK);
    }

    @Test
    @DisplayName("板块簇敞口超 25% 才提示")
    void clusterExposure() {
        PortfolioRules.ClusterExposure under = new PortfolioRules.ClusterExposure("MEME",
                List.of("DOGE-USDT-SWAP", "PEPE-USDT-SWAP"), 2_000d);
        assertThat(PortfolioRules.clusterExposure(List.of(under), 10_000d).get(0).level())
                .isEqualTo(HealthLevel.OK);

        PortfolioRules.ClusterExposure over = new PortfolioRules.ClusterExposure("MEME",
                List.of("DOGE-USDT-SWAP", "PEPE-USDT-SWAP"), 3_000d);
        RuleResult r = PortfolioRules.clusterExposure(List.of(over), 10_000d).get(0);
        assertThat(r.level()).isEqualTo(HealthLevel.WATCH);
        assertThat(r.message()).contains("MEME");
    }

    @Test
    @DisplayName("回撤按同账本峰值算，浮盈为正也不把高回撤判成 OK")
    void drawdownIsReportedRegardlessOfUnrealizedSign() {
        RuleResult loss = PortfolioRules.accountDrawdown(8_200d, 10_000d, -500d, "REAL");
        assertThat(loss.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(loss.message()).contains("实盘账户权益");

        RuleResult floatingProfit = PortfolioRules.accountDrawdown(8_200d, 10_000d, 300d, "REAL");
        assertThat(floatingProfit.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(floatingProfit.message()).contains("实盘账户权益");

        RuleResult shadow = PortfolioRules.accountDrawdown(8_200d, 10_000d, 300d, "SHADOW");
        assertThat(shadow.level()).isEqualTo(HealthLevel.CRITICAL);
        assertThat(shadow.message()).contains("影子账本权益");
    }

    @Test
    @DisplayName("账户回撤只提示，不参与阻断下单")
    void drawdownDoesNotBlockTrading() {
        assertThat(HealthRules.find(HealthRules.ACCOUNT_DRAWDOWN).blocking()).isFalse();
    }

    @Test
    @DisplayName("缺少权益时只能 UNKNOWN")
    void missingEquityYieldsUnknown() {
        List<RuleResult> results = PortfolioRules.coinExposure(
                List.of(new PortfolioRules.CoinExposure("BTC-USDT-SWAP", 100d, 100d, "A")), 0d, Map.of());
        assertThat(results).hasSize(1);
        assertThat(results.get(0).level()).isEqualTo(HealthLevel.UNKNOWN);
    }

    @Test
    @DisplayName("币种归簇：已知归入所属板块，未知归 OTHER 而不是被隐藏")
    void clusterOf() {
        assertThat(PortfolioRules.clusterOf("BTC-USDT-SWAP")).isEqualTo("MAJOR");
        assertThat(PortfolioRules.clusterOf("PEPE-USDT-SWAP")).isEqualTo("MEME");
        assertThat(PortfolioRules.clusterOf("XYZ-USDT-SWAP")).isEqualTo("OTHER");
        assertThat(PortfolioRules.clusterOf(null)).isEqualTo("OTHER");
    }
}
