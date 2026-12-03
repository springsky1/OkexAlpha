package com.okexalpha.service.storage;

import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.okexalpha.repository.BackfillJobRepository;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.ShadowRepository;

/**
 * 保留期治理：把「只涨不删」的流水表按天裁剪。
 *
 * <p>为什么需要这个服务（2026-12-02 取证）：okx_health_verdict 477 MB / 120 万行、
 * okx_api_call_log 606 MB / 338 万行、okx_portfolio_snapshot 647 MB / 11.7 万行、
 * okx_backfill_task 360 MB / 77.6 万行——四张表都没有任何清理代码，全库只有 okx_health_check
 * 带保留期。照这个日增速度光它们每年就要吃掉 40 GB 以上，还会拖慢所有扫它们的
 * 运维查询（api 成功率窗口统计要全表聚合，回填状态页要 count 全表）。</p>
 *
 * <p><b>保留期口径（2026-12-03 用户定）</b>：行情基础数据（okx_kline / okx_funding_rate）
 * <b>永久保留</b>，不设 drop_chunks；运行产生的派生数据统一保留 <b>一年</b>。
 * 本服务只删派生流水与回测批次，<b>绝不碰 K 线</b>——K 线的体积靠 Timescale 列存压缩解决
 * （2026-12-03 实测 102 GB → 10 GB），不靠删。</p>
 *
 * <p>为什么分批删：一条 DELETE 删几百万行会长时间持有行锁、产生巨量 WAL 与死元组，反而
 * 把 autovacuum 压垮。这里每批 {@code batch-size} 行、单表单轮最多 {@code max-batches} 批，
 * 一轮跑不完下一轮接着删，把压力摊平到多个短事务里。</p>
 *
 * <p>为什么删失败只记日志：这是运维清理，不能因为一张表删不动（锁等待、超时、统计信息过期）
 * 就让整轮中断，更不能让它把调度线程打死。各表互相独立，各自失败各自重试。</p>
 *
 * <p>为什么默认全是一年：一年的窗口足够覆盖「跑一批回测 → 隔几个月对比结论」这种真实节奏，
 * 又不会无限膨胀。四张流水表在一年窗口下的估算增量合计约 20 GB，相对本次瘦身释放的 130 GB
 * 仍是可接受的开销；再往后如果涨得难受，改配置即可，不用改代码。</p>
 */
@Component
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);

    private final ShadowRepository shadowRepository;
    private final HealthVerdictRepository healthVerdictRepository;
    private final BackfillJobRepository backfillJobRepository;
    private final BacktestRepository backtestRepository;

    private final boolean enabled;
    private final int apiLogDays;
    private final int healthVerdictDays;
    private final int portfolioSnapshotDays;
    private final int backfillTaskDays;
    private final int backtestRunDays;
    private final int batchSize;
    private final int maxBatches;

    public RetentionService(ShadowRepository shadowRepository, HealthVerdictRepository healthVerdictRepository,
            BackfillJobRepository backfillJobRepository, BacktestRepository backtestRepository,
            @Value("${okx.retention.enabled:true}") boolean enabled,
            @Value("${okx.retention.api-log-days:365}") int apiLogDays,
            @Value("${okx.retention.health-verdict-days:365}") int healthVerdictDays,
            @Value("${okx.retention.portfolio-snapshot-days:365}") int portfolioSnapshotDays,
            @Value("${okx.retention.backfill-task-days:365}") int backfillTaskDays,
            @Value("${okx.retention.backtest-run-days:365}") int backtestRunDays,
            @Value("${okx.retention.batch-size:20000}") int batchSize,
            @Value("${okx.retention.max-batches:40}") int maxBatches) {
        this.shadowRepository = shadowRepository;
        this.healthVerdictRepository = healthVerdictRepository;
        this.backfillJobRepository = backfillJobRepository;
        this.backtestRepository = backtestRepository;
        this.enabled = enabled;
        this.apiLogDays = apiLogDays;
        this.healthVerdictDays = healthVerdictDays;
        this.portfolioSnapshotDays = portfolioSnapshotDays;
        this.backfillTaskDays = backfillTaskDays;
        this.backtestRunDays = backtestRunDays;
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    /**
     * 一轮裁剪的结果：各字段是这一轮实际删除的行数/批次数。
     *
     * @param skipped true 表示开关关掉了，这一轮什么都没做（区别于「跑了但没到期数据」的全 0）
     */
    public record RetentionReport(long apiCallLog, long healthVerdict, long portfolioSnapshot, long backfillTask,
            long backtestRun, boolean skipped) {

        public long total() {
            return apiCallLog + healthVerdict + portfolioSnapshot + backfillTask + backtestRun;
        }
    }

    /** 定时入口：fixedDelay（上一轮跑完再等 interval-ms），首轮延迟 3 分钟避开启动风暴。 */
    @Scheduled(fixedDelayString = "${okx.retention.interval-ms:3600000}",
            initialDelayString = "${okx.retention.initial-delay-ms:180000}")
    public void tick() {
        runOnce();
    }

    /** 立刻跑一轮（定时任务与手动触发共用）。 */
    public RetentionReport runOnce() {
        if (!enabled) {
            log.debug("retention disabled by okx.retention.enabled=false");
            return new RetentionReport(0L, 0L, 0L, 0L, 0L, true);
        }
        long apiLog = drain("okx_api_call_log", batchSize,
                () -> shadowRepository.purgeApiCallLog(apiLogDays, batchSize));
        long verdict = drain("okx_health_verdict", batchSize,
                () -> healthVerdictRepository.purgeOlderThan(healthVerdictDays, batchSize));
        long snapshot = drain("okx_portfolio_snapshot", batchSize,
                () -> shadowRepository.purgePortfolioSnapshots(portfolioSnapshotDays, batchSize));
        long backfill = drain("okx_backfill_task", batchSize,
                () -> backfillJobRepository.purgeTerminalTasks(backfillTaskDays, batchSize));
        // 回测批次一批只删几个 run，但每个 run 靠外键级联带走几十万行成交与曲线
        long backtest = drain("okx_backtest_run", backtestBatch(),
                () -> backtestRepository.purgeExpiredRuns(backtestRunDays, backtestBatch()));
        RetentionReport report = new RetentionReport(apiLog, verdict, snapshot, backfill, backtest, false);
        if (report.total() > 0) {
            log.info("retention purged {} units: api_log={}, verdict={}, snapshot={}, backfill_task={}, backtest_run={}",
                    report.total(), apiLog, verdict, snapshot, backfill, backtest);
        }
        return report;
    }

    /**
     * 回测一批最多删几个 run。批次本身远小于流水行数，但级联删除的行数是几十万级的，
     * 所以固定压到 {@code batchSize / 2000}（默认 2 万 → 10 个 run），避免一批删太久。
     */
    private int backtestBatch() {
        return Math.max(1, batchSize / 2000);
    }

    /**
     * 反复删除，直到某一批删不满（说明已到头）或达到批数上限。
     *
     * <p>「删不满就停」是这里唯一能判断「删干净了」的信号：子查询 LIMIT 只有一步，
     * 返回行数小于批大小就意味着这一轮已经把超期数据取空了。</p>
     *
     * @return 这一轮累计删除的行数/批次数
     */
    private long drain(String label, int batchLimit, IntSupplier batch) {
        long total = 0L;
        try {
            for (int i = 0; i < maxBatches; i++) {
                int removed = batch.getAsInt();
                total += removed;
                if (removed < batchLimit) {
                    break;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("retention purge failed for {} (will retry next round): {}", label, ex.getMessage());
        }
        return total;
    }
}
