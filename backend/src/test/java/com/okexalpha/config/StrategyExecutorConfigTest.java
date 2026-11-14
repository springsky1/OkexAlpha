package com.okexalpha.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 回测池容量回归：编排任务阻塞占一个线程，币级 fanout 最多 50 个（BacktestService.MAX_COINS），
 * 池子必须一次全收下 —— 2026-11-14 run 879（50 币）就是被 16 深的队列拒掉整批 FAILED 的。
 */
class StrategyExecutorConfigTest {

    private OkxProperties properties(int threads) {
        OkxProperties props = mock(OkxProperties.class, RETURNS_DEEP_STUBS);
        when(props.strategy().backtest().threads()).thenReturn(threads);
        return props;
    }

    @Test
    @DisplayName("50 个币级任务一次性提交不被拒绝，且都跑完")
    void acceptsMaxCoinsFanout() throws Exception {
        ThreadPoolTaskExecutor executor = new StrategyExecutorConfig().strategyBacktestExecutor(properties(2));
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(3);
            assertThat(executor.getQueueCapacity()).isGreaterThanOrEqualTo(50);

            List<CompletableFuture<Void>> futures = new ArrayList<>();
            assertThatCode(() -> {
                for (int i = 0; i < 50; i++) {
                    futures.add(CompletableFuture.runAsync(() -> {
                    }, executor));
                }
            }).doesNotThrowAnyException();

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("threads=0 时夹到 1 个工作线程（池子 2）")
    void threadFloor() {
        ThreadPoolTaskExecutor executor = new StrategyExecutorConfig().strategyBacktestExecutor(properties(0));
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
        } finally {
            executor.shutdown();
        }
    }
}
