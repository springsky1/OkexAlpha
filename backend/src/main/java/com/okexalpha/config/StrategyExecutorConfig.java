package com.okexalpha.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.service.strategy.BacktestService;

/**
 * 回测执行线程池：与补拉线程池隔离，避免回测把 HTTP 抓取任务挤掉。
 *
 * <p>回测是纯 CPU + 本地 PG 读，工作线程数由 {@code okx.strategy.backtest.threads} 控制（默认 2）。</p>
 *
 * <p>池子要多留一个线程，原因（2026-11-14 实测 run 879 失败）：
 * 编排任务 {@code run(runId, plan)} 自己也跑在这个池里，并且阻塞在
 * {@code CompletableFuture.allOf(...).join()} 上等波次跑完；若 core=max=threads，
 * 可用槽位会少一个，提交即抛 {@code TaskRejectedException}。</p>
 *
 * <p>2026-11-19 起币数上限提到 {@link BacktestService#MAX_COINS}（600），fanout 改为
 * 「按 threads 分波提交」（见 {@code BacktestService#run}）：同时只会有 threads 个子任务在跑，
 * 队列 256 只用于吸收编辑/取消等瞬时任务，不再是币数的瓶颈，也避免 600 条 1m 序列同时常驻。</p>
 */
@Configuration
public class StrategyExecutorConfig {

    /** 波次 fanout 后同时排队的最多是一个波次（threads 个）+ 取消/查询类瞬时任务，256 足够。 */
    private static final int QUEUE_CAPACITY = 256;

    /**
     * 自动寻优执行线程：单线程串行。
     *
     * <p>它只做编排（提交回测 → 轮询 → 提升 → 影子 tick → 真实单），真正吃 CPU 的是回测池；
     * 单线程保证「同一时刻只有一个自动寻优管线」，与 service 内的 CAS 幂等位互为兜底。</p>
     */
    @Bean(name = "autopilotExecutor")
    public ThreadPoolTaskExecutor autopilotExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(8);
        executor.setThreadNamePrefix("autopilot-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    @Bean(name = "strategyBacktestExecutor")
    public ThreadPoolTaskExecutor strategyBacktestExecutor(OkxProperties properties) {
        int threads = Math.max(1, properties.strategy().backtest().threads());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads + 1);
        executor.setMaxPoolSize(threads + 1);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setThreadNamePrefix("backtest-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
