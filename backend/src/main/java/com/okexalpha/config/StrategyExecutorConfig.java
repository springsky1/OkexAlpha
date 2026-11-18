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
 * <p>池子要多留一个线程和一个足够深的队列，原因（2026-11-14 实测 run 879 失败）：
 * 编排任务 {@code run(runId, plan)} 自己也跑在这个池里，并且阻塞在
 * {@code CompletableFuture.allOf(...).join()} 上等所有币跑完；它按币 fanout 最多
 * {@link BacktestService#MAX_COINS}（50）个子任务。若 core=max=threads 且队列只有 16，
 * 可用槽位 = (threads - 1) + 16 = 17 &lt; 50，第 18 次提交就抛
 * {@code TaskRejectedException: ExecutorService in active state did not accept task}，
 * 整个回测被判 FAILED（币数 &gt; 17 的组合永远跑不完）。</p>
 *
 * <p>因此：core/max = threads + 1（1 个给编排，threads 个真正算），队列 256
 * （&gt; MAX_COINS 50，留出同一时刻多个 run 的余量）。</p>
 */
@Configuration
public class StrategyExecutorConfig {

    /** 与 BacktestService.MAX_COINS 对齐：队列至少要能装下一轮 fanout。 */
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
