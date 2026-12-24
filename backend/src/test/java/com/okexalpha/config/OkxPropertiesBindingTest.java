package com.okexalpha.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * 配置绑定回归测试。
 *
 * <p>本仓没有 @SpringBootTest（不启 Spring 上下文），历史上 record 多写一个兼容构造器就能让
 * Spring Boot 的构造器绑定静默放弃、把整块配置绑成 null——单测全绿但 jar 启动即 NPE。
 * 这里用 ApplicationContextRunner 真正走一遍 yml 绑定，把这类缺陷钉死在单测里。
 */
class OkxPropertiesBindingTest {

    private static final String[] YML_KEYS = {
            "okx.base-url=https://www.okx.com",
            "okx.connect-timeout-ms=10000",
            "okx.read-timeout-ms=20000",
            "okx.user-agent=OkexAlpha/0.1",
            "okx.retry.max-attempts=3",
            "okx.retry.base-backoff-ms=500",
            "okx.rate-limit.enabled=true",
            "okx.rate-limit.instruments-per-2s=16",
            "okx.rate-limit.candles-per-2s=16",
            "okx.rate-limit.funding-per-2s=8",
            "okx.rate-limit.rubik-per-2s=4",
            "okx.rate-limit.books-per-2s=4",
            "okx.rate-limit.global-per-2s=30",
            "okx.backfill.worker-threads=8",
            "okx.backfill.queue-capacity=64",
            "okx.backfill.page-limit=300",
            "okx.backfill.auto-resume=true",
            "okx.backfill.max-tasks-per-job=5000",
            "okx.backfill.coverage-skip=true",
            "okx.backfill.coverage-refresh-ms=86400000",
            "okx.backfill.coverage-refresh-ms-by-bar.1m=180000",
            "okx.backfill.coverage-refresh-ms-by-bar.5m=900000",
            "okx.sync.include-options=true",
            "okx.schedule.enabled=false",
            "okx.api-log.enabled=true",
            "okx.db.auto-init=true",
            "okx.db.migrate=true",
            "okx.db.relax-sync-commit=true",
            "okx.db.commit-every-pages=5",
            "okx.strategy.enabled=true",
            "okx.strategy.shadow.tick-interval-ms=5000",
            "okx.strategy.health.interval-ms=60000",
            "okx.strategy.health.auto-exit=false",
            "okx.strategy.health.auto-exit-mode=OFF",
            "okx.strategy.health.horizon-hours=4",
            "okx.strategy.health.action-cooldown-ms=1800000",
            "okx.strategy.health.min-utilization-pct=20",
            "okx.strategy.health.max-utilization-pct=60",
            "okx.strategy.backtest.threads=2",
            "okx.strategy.backtest.default-sample-size=400",
            "okx.strategy.backtest.max-combos=0",
            "okx.strategy.backtest.pages-per-second=6.3",
            "okx.strategy.trading.enabled=false",
            "okx.strategy.trading.mode=SHADOW",
            "okx.strategy.trading.fee-taker=0.0005",
            "okx.strategy.trading.fee-maker=0.0002",
            "okx.strategy.trading.slippage-bps=2",
            "okx.strategy.trading.max-positions=50",
            "okx.strategy.trading.max-shadow-positions=50",
            "okx.strategy.trading.capital-per-coin-usd=0",
            "okx.strategy.trading.max-daily-notional-usd=500",
            "okx.strategy.trading.min-lot-sizing=false",
            "okx.strategy.trading.daily-batch.enabled=false",
            "okx.strategy.trading.daily-batch.cron=0 30 8 * * *",
            "okx.strategy.screener.enabled=false",
            "okx.strategy.screener.interval-ms=300000",
            "okx.strategy.screener.top-n=10",
            "okx.strategy.screener.max-positions=10",
            "okx.strategy.screener.capital-usd=100",
            "okx.strategy.screener.entry-rule=ALWAYS_IN",
            "okx.strategy.screener.ttl-ms=900000",
            "okx.strategy.screener.weights.turnover=0.35",
            "okx.strategy.screener.weights.spread=-0.20",
            "okx.strategy.screener.weights.exit-impact=-0.20",
            "okx.strategy.screener.weights.sigma=0.15",
            "okx.strategy.screener.weights.bounce=-0.10",
    };

    @Configuration
    @EnableConfigurationProperties(OkxProperties.class)
    static class Binding {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Binding.class);

    @Test
    @DisplayName("okx.* 全部嵌套 record 都能被构造器绑定，不会绑成 null")
    void bindsEveryNestedRecord() {
        runner.withPropertyValues(YML_KEYS).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            OkxProperties p = ctx.getBean(OkxProperties.class);
            assertThat(p.rateLimit()).as("rateLimit").isNotNull();
            assertThat(p.rateLimit().booksPer2s()).isEqualTo(4);
            assertThat(p.retry()).as("retry").isNotNull();
            assertThat(p.backfill()).as("backfill").isNotNull();
            assertThat(p.backfill().coverageRefreshMsFor("1m")).isEqualTo(180_000L);
            assertThat(p.backfill().coverageRefreshMsFor("5m")).isEqualTo(900_000L);
            assertThat(p.backfill().coverageRefreshMsFor("3m")).isEqualTo(86_400_000L);
            assertThat(p.sync()).as("sync").isNotNull();
            assertThat(p.schedule()).as("schedule").isNotNull();
            assertThat(p.apiLog()).as("apiLog").isNotNull();
            assertThat(p.db()).as("db").isNotNull();
            assertThat(p.strategy()).as("strategy").isNotNull();
            assertThat(p.strategy().shadow()).as("strategy.shadow").isNotNull();
            assertThat(p.strategy().health()).as("strategy.health").isNotNull();
            assertThat(p.strategy().backtest()).as("strategy.backtest").isNotNull();
            assertThat(p.strategy().trading()).as("strategy.trading").isNotNull();
            assertThat(p.strategy().trading().dailyBatch()).as("strategy.trading.dailyBatch").isNotNull();
            assertThat(p.strategy().screener()).as("strategy.screener").isNotNull();
            assertThat(p.strategy().screener().weights()).as("strategy.screener.weights").isNotNull();
            assertThat(p.strategy().screener().weights().turnover()).as("screener.weights.turnover").isEqualTo(0.35d);
            assertThat(p.strategy().screener().weights().bounce()).as("screener.weights.bounce").isEqualTo(-0.10d);
            assertThat(p.strategy().screener().topN()).as("screener.topN").isEqualTo(10);
            assertThat(p.strategy().health().effectiveAutoExitMode()).isEqualTo("OFF");
            assertThat(p.strategy().health().effectiveHorizonHours()).isEqualTo(4d);
        });
    }

    @Test
    @DisplayName("缺 books-per-2s 时仍能绑定，取 record 默认 0 而不是 NPE")
    void missingBooksKeyStillBinds() {
        String[] without = java.util.Arrays.stream(YML_KEYS)
                .filter(k -> !k.startsWith("okx.rate-limit.books-per-2s"))
                .toArray(String[]::new);
        runner.withPropertyValues(without).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            OkxProperties p = ctx.getBean(OkxProperties.class);
            assertThat(p.rateLimit()).isNotNull();
            assertThat(p.rateLimit().booksPer2s()).isZero();
        });
    }

    @Test
    @DisplayName("Health 的两个派生方法对非法取值退化为 OFF / 4h")
    void healthDegradesOnBadValues() {
        runner.withPropertyValues(YML_KEYS)
                .withPropertyValues("okx.strategy.health.auto-exit-mode=SOMETHING",
                        "okx.strategy.health.horizon-hours=-1")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    OkxProperties.Strategy.Health h = ctx.getBean(OkxProperties.class).strategy().health();
                    assertThat(h.effectiveAutoExitMode()).isEqualTo("OFF");
                    assertThat(h.effectiveHorizonHours()).isEqualTo(4d);
                });
    }
}
