package com.okexalpha.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * okx.* 配置。全部以 record 做构造器绑定（application.yml 中每个键都有默认值）。
 */
@ConfigurationProperties(prefix = "okx")
public record OkxProperties(
        String baseUrl,
        int connectTimeoutMs,
        int readTimeoutMs,
        String userAgent,
        Retry retry,
        RateLimit rateLimit,
        Backfill backfill,
        Sync sync,
        Schedule schedule,
        ApiLog apiLog,
        Db db,
        Strategy strategy) {

    public record Retry(int maxAttempts, long baseBackoffMs) {
    }

    /**
     * @param enabled          限流总开关
     * @param instrumentsPer2s /public/instruments 每 2 秒配额
     * @param candlesPer2s     K 线三兄弟（history-candles / history-index-candles / history-mark-price-candles）共享的每 2 秒配额
     * @param fundingPer2s     资金费率相关接口每 2 秒配额
     * @param rubikPer2s       rubik 统计接口每 2 秒配额
     * @param globalPer2s      所有 REST 调用合计的每 2 秒配额（保护 IP 级总配额）
     * @param booksPer2s       盘口 /market/books 每 2 秒配额（健康度 V3 的点差采样专用，单独成组避免与行情抢额）
     */
    public record RateLimit(boolean enabled, int instrumentsPer2s, int candlesPer2s, int fundingPer2s, int rubikPer2s,
            int globalPer2s, int booksPer2s) {
    }

    /**
     * @param workerThreads     单 job 内并发执行的 task 数（也是 job 派发线程池大小）
     * @param queueCapacity     派发队列容量
     * @param pageLimit         每页行数（也是单次上游请求的行数上限）
     * @param autoResume        重启后自动恢复未完成的 job
     * @param maxTasksPerJob    单 job 最多 task 数
     * @param coverageSkip      补拉前先查库内覆盖率，只拉缺失区间；关闭后恢复整段重拉（写入仍幂等，只是白费上游配额）
     * @param coverageRefreshMs 尾部强制重拉 horizon：请求窗口末端距 now 不超过该值时，连同最年轻的已落库 K 线
     *                          一起重拉（OKX 的 K 线要过一会儿才 confirm，值会变）；0 = 只补缺口
     */
    public record Backfill(int workerThreads, int queueCapacity, int pageLimit, boolean autoResume,
            int maxTasksPerJob, boolean coverageSkip, long coverageRefreshMs,
            java.util.Map<String, Long> coverageRefreshMsByBar) {

        public Backfill {
            coverageRefreshMsByBar = coverageRefreshMsByBar == null ? java.util.Map.of()
                    : java.util.Map.copyOf(coverageRefreshMsByBar);
        }

        /**
         * 某周期的尾部强制重拉 horizon：优先取按周期配置（3×周期，只重拉最新几根易变 K 线），
         * 未列出或 <=0 时回退全局 {@code coverageRefreshMs}。
         */
        public long coverageRefreshMsFor(String bar) {
            Long perBar = bar == null ? null : coverageRefreshMsByBar.get(bar);
            return perBar != null && perBar > 0L ? perBar : coverageRefreshMs;
        }
    }

    public record Sync(boolean includeOptions) {
    }

    public record Schedule(boolean enabled) {
    }

    public record ApiLog(boolean enabled) {
    }

    /**
     * @param autoInit         启动时执行 db/schema.sql 建表
     * @param migrate          启动时应用 db/migrations/*.sql 增量迁移
     * @param relaxSyncCommit  批量补拉写入时 SET LOCAL synchronous_commit = off（免每页等待 WAL fsync）
     * @param commitEveryPages 每 N 页合并成一个事务提交（1 = 每页一事务）
     */
    public record Db(boolean autoInit, boolean migrate, boolean relaxSyncCommit, int commitEveryPages) {

        public Db {
            commitEveryPages = commitEveryPages < 1 ? 1 : commitEveryPages;
        }
    }

    /**
     * 策略（阶段 C）配置。
     *
     * @param enabled 总开关；false 时不注册影子引擎与健康度调度
     */
    public record Strategy(boolean enabled, Shadow shadow, Health health, Backtest backtest, Trading trading,
            Screener screener) {

        /** @param tickIntervalMs 影子引擎每轮间隔（默认 5s） */
        public record Shadow(long tickIntervalMs) {
        }

        /**
         * @param intervalMs        健康度检查间隔（默认 60s）
         * @param autoExit          触发 FAIL 级规则时是否自动清空影子持仓
         * @param minUtilizationPct 资金利用率下限（低于则 WARN）
         * @param maxUtilizationPct 资金利用率上限（高于则 WARN）
         * @param autoExitMode      自动处置档位：OFF 只提示 / REDUCE 减半 / FULL 全平；空值按 autoExit 折算
         * @param horizonHours      概率折算的时间窗（小时）：P 表示这么多小时内被击穿的概率
         * @param actionCooldownMs  同一对象一次处置之后的冷却窗口：窗口内不再重复动手（G4），<=0 表示不冷却
         */
        public record Health(long intervalMs, boolean autoExit, int minUtilizationPct, int maxUtilizationPct,
                String autoExitMode, double horizonHours, long actionCooldownMs) {

            // 刻意不提供少一个参数的便捷构造：record 有两条构造器时 Spring 的绑定会挑错那条，
            // 整个 strategy.health 绑成 null（实测 OkxPropertiesBindingTest 会红）。少写 action-cooldown-ms
            // 时由 yml 的默认值兜底，而不是靠 Java 重载。

            /** 规范化后的处置档位：只认 OFF / REDUCE / FULL，其余一律 OFF（宁可不动手）。 */
             public String effectiveAutoExitMode() {
                 if (autoExitMode == null) {
                     return autoExit ? "FULL" : "OFF";
                 }
                 String mode = autoExitMode.trim().toUpperCase(java.util.Locale.ROOT);
                 return switch (mode) {
                     case "FULL" -> "FULL";
                     case "REDUCE" -> "REDUCE";
                     default -> "OFF";
                 };
             }

             /** 概率折算时间窗（小时），非法值退回 4h。 */
             public double effectiveHorizonHours() {
                 return horizonHours > 0d && Double.isFinite(horizonHours) ? horizonHours : 4d;
             }
         }

        /**
         * @param threads          回测并行线程数
         * @param defaultSampleSize 未显式指定 combos 时的抽样数（0 = 全网格）
         * @param maxCombos        组合数上限（0 = 不限制；网格规模另有 ParamRanges 展开护栏）
         * @param pagesPerSecond   估算用页吞吐（与实测标定一致）
         */
        public record Backtest(int threads, int defaultSampleSize, int maxCombos, double pagesPerSecond) {
        }

        /**
         * 交易配置。默认 mode=SHADOW（纯本地记账，不发单）；DEMO/REAL 需要密钥 + enabled=true + CONFIRM。
         *
         * @param enabled            是否允许真正下单（SHADOW 下无意义）
         * @param mode               SHADOW / DEMO / REAL
         * @param feeTaker           吃单手续费率
         * @param feeMaker           挂单手续费率
         * @param slippageBps        回测/影子撮合的滑点（基点）
         * @param maxPositions       最大同时持仓数（真实账户侧：REAL_POSITION_LIMIT 用它比对真实持仓数）
         * @param maxShadowPositions 影子账本自己的同时持仓名额（与真实账户无关；影子只做策略跟踪复盘）
         * @param capitalPerCoinUsd  每币分配资金（0 = 平均分配）
         * @param maxDailyNotionalUsd 每日批次最大名义金额
         * @param minLotSizing       开仓只开平台最小张数（保证金 = 1 张名义 ÷ 杠杆），不按资金放大
         */
        public record Trading(boolean enabled, String mode, String apiKey, String secretKey, String passphrase,
                double feeTaker, double feeMaker, double slippageBps, int maxPositions, int maxShadowPositions,
                double capitalPerCoinUsd, double maxDailyNotionalUsd, boolean minLotSizing, DailyBatch dailyBatch) {

            /** @param cron 每日批次时间（默认 08:30，默认关闭） */
            public record DailyBatch(boolean enabled, String cron) {
            }
        }

        /**
         * 独立「筛选 → 开单」模块（StrategyScreener）配置。
         *
         * <p>与 AutopilotService 的自动策略互不影响：这里只负责周期性地把全市场 USDT 永续过一遍硬过滤、
         * 打分排名，再对排名前列且当前没有持仓的标的开一张影子单。默认关闭。</p>
         *
         * @param enabled      总开关；false 时不跑定时筛选
         * @param intervalMs   两轮筛选之间的间隔（默认 5 分钟：1H K 线窗口一天只变 24 次，更密没有信息增益）
         * @param topN         每轮参与开单的前 N 名
         * @param maxPositions 影子账本总名额上限（与 okx.strategy.trading.max-shadow-positions 取小）
         * @param capitalUsd   单笔分配的保证金（默认 100；实际下单仍受 okx_min_order 最小张数约束）
         * @param entryRule    进场规则：ALWAYS_IN / BREAKOUT / EMA_CROSS；v1 只实现 ALWAYS_IN
         * @param ttlMs        信号有效期；超时未采纳即置 EXPIRED
         * @param weights       打分权重（见 {@link Weights}）
         */
        public record Screener(boolean enabled, long intervalMs, int topN, int maxPositions, double capitalUsd,
                String entryRule, long ttlMs, Weights weights,
                boolean realEnabled, Long realStrategyId, double realInitOrdAmtUsd,
                int realMaxOpenOrders, int realMaxOrdersPerRun, int realMaxOrdersPerDay) {

            /**
             * 打分权重，五项都作用在「分位」上而不是原始值上。
             *
             * <p>分位域里 0.5 是中位数、1 是最大；正向因子（成交额、波动）直接加权，
             * 负向因子（点差、离场冲击、逆向反弹）在 yml 里写成负数，这样总分 =
             * sum(weight * pctl)，越大越好，不需要在代码里再区分方向。</p>
             *
             * @param turnover   24h 成交额分位（正向，默认 0.35）
             * @param spread     中位点差分位（负向，默认 -0.20）
             * @param exitImpact 离场冲击分位（负向，默认 -0.20）
             * @param sigma      1h 波动分位（正向，默认 0.15）
             * @param bounce     30d 最大逆向反弹分位（负向，默认 -0.10）
             */
            public record Weights(double turnover, double spread, double exitImpact, double sigma, double bounce) {
            }
        }
    }

    /** 单测/工具用默认配置。 */
    public static OkxProperties defaults() {
        return new OkxProperties(
                "https://www.okx.com", 10000, 20000, "OkexAlpha/0.1 (+https://github.com/springsky1/OkexAlpha)",
                new Retry(3, 500),
                new RateLimit(true, 16, 16, 8, 4, 30, 4),
                new Backfill(8, 64, 300, true, 5000, true, 86_400_000L, java.util.Map.of()),
                new Sync(true),
                new Schedule(false),
                new ApiLog(true),
                new Db(true, true, true, 5),
                new Strategy(true,
                        new Strategy.Shadow(5000L),
                        new Strategy.Health(60000L, true, 20, 60, "FULL", 4d, 1_800_000L),
                        new Strategy.Backtest(2, 400, 0, 6.3d),
                        new Strategy.Trading(false, "SHADOW", null, null, null, 0.0005d, 0.0002d, 2d, 50, 50, 0d,
                                500d, false, new Strategy.Trading.DailyBatch(false, "0 30 8 * * *")),
                        new Strategy.Screener(false, 300_000L, 10, 10, 100d, "ALWAYS_IN", 900_000L,
                                new Strategy.Screener.Weights(0.35d, -0.20d, -0.20d, 0.15d, -0.10d),
                                false, null, 0d, 10, 3, 5)));
    }
}
