package com.okexalpha.service.storage;

import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.okexalpha.repository.BackfillJobRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.ShadowRepository;

/**
 * 保留期治理：把「只涨不删」的四张流水表按天裁剪。
 *
 * <p>为什么需要这个服务（2026-12-02 取证）：okx_health_verdict 477 MB / 120 万行、
 * okx_api_call_log 606 MB / 338 万行、okx_portfolio_snapshot 647 MB / 11.7 万行、
 * okx_backfill_task 360 MB / 77.6 万行——四张表都没有任何清理代码，全库只有 okx_health_check
 * 带 7 天保留期。照这个日增速度光它们每年就要吃掉 40 GB 以上，还会拖慢所有扫它们的
 * 运维查询（api 成功率窗口统计要全表聚合，回填状态页要 count 全表）。</p>
 *
 * <p>为什么分批删：一条 DELETE 删几百万行会长时间持有行锁、产生巨量 WAL 与死元组，反而
 * 把 autovacuum 压垮。这里每批 {@code batch-size} 行、单表单轮最多 {@code max-batches} 批，
 * 一轮跑不完下一轮接着删，把压力摊平到多个短事务里。</p>
 *
 * <p>为什么删失败只记日志：这是运维清理，不能因为一张表删不动（锁等待、超时、统计信息过期）
 * 就让整轮中断，更不能让它把调度线程打死。四张表互相独立，各自失败各自重试。</p>
 *
 * <p>为什么默认 14/30/90/30 天：api 调用日志只服务过去一小时的限流/成功率统计，14 天足够
 * 回溯一次事故；判定流水要等 24h 观察窗回填，30 天覆盖「回填 + 复盘」；组合快照是曲线数据，
 * 90 天足够看季度走势；补拉任务终态只是审计痕迹，30 天足够回答「上周那批导了多久」。</p>
 */
@Component
public class RetentionService {

    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);

    private final ShadowRepository shadowRepository;
    private final HealthVerdictRepository healthVerdictRepository;
    private final BackfillJobRepository backfillJobRepository;

    private final boolean enabled;
    private final int apiLogDays;
    private final int healthVerdictDays;
    private final int portfolioSnapshotDays;
    private final int backfillTaskDays;
    private final int batchSize;
    private final int maxBatches;

    public RetentionService(ShadowRepository shadowRepository, HealthVerdictRepository healthVerdictRepository,
            BackfillJobRepository backfillJobRepository,
            @Value("${okx.retention.enabled:true}") boolean enabled,
            @Value("${okx.retention.api-log-days:14}") int apiLogDays,
            @Value("${okx.retention.health-verdict-days:30}") int healthVerdictDays,
            @Value("${okx.retention.portfolio-snapshot-days:90}") int portfolioSnapshotDays,
            @Value("${okx.retention.backfill-task-days:30}") int backfillTaskDays,
            @Value("${okx.retention.batch-size:20000}") int batchSize,
            @Value("${okx.retention.max-batches:40}") int maxBatches) {
        this.shadowRepository = shadowRepository;
        this.healthVerdictRepository = healthVerdictRepository;
        this.backfillJobRepository = backfillJobRepository;
        this.enabled = enabled;
        this.apiLogDays = apiLogDays;
        this.healthVerdictDays = healthVerdictDays;
        this.portfolioSnapshotDays = portfolioSnapshotDays;
        this.backfillTaskDays = backfillTaskDays;
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    /**
     * 一轮裁剪的结果：各字段是这一轮实际删除的行数。
     *
     * @param skipped true 表示开关关掉了，这一轮什么都没做（区别于「跑了但没到期数据」的四个 0）
     */
    public record RetentionReport(long apiCallLog, long healthVerdict, long portfolioSnapshot, long backfillTask,
            boolean skipped) {

        public long total() {
            return apiCallLog + healthVerdict + portfolioSnapshot + backfillTask;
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
            return new RetentionReport(0L, 0L, 0L, 0L, true);
        }
        long apiLog = drain("okx_api_call_log", () -> shadowRepository.purgeApiCallLog(apiLogDays, batchSize));
        long verdict = drain("okx_health_verdict",
                () -> healthVerdictRepository.purgeOlderThan(healthVerdictDays, batchSize));
        long snapshot = drain("okx_portfolio_snapshot",
                () -> shadowRepository.purgePortfolioSnapshots(portfolioSnapshotDays, batchSize));
        long backfill = drain("okx_backfill_task",
                () -> backfillJobRepository.purgeTerminalTasks(backfillTaskDays, batchSize));
        RetentionReport report = new RetentionReport(apiLog, verdict, snapshot, backfill, false);
        if (report.total() > 0) {
            log.info("retention purged {} rows: api_log={}, verdict={}, snapshot={}, backfill_task={}",
                    report.total(), apiLog, verdict, snapshot, backfill);
        }
        return report;
    }

    /**
     * 反复删除，直到某一批删不满（说明已到头）或达到批数上限。
     *
     * <p>「删不满就停」是这里唯一能判断「删干净了」的信号：子查询 LIMIT 只有一步，
     * 返回行数小于批大小就意味着这一轮已经把超期数据取空了。</p>
     *
     * @return 这一轮累计删除的行数
     */
    private long drain(String label, IntSupplier batch) {
        long total = 0L;
        try {
            for (int i = 0; i < maxBatches; i++) {
                int removed = batch.getAsInt();
                total += removed;
                if (removed < batchSize) {
                    break;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("retention purge failed for {} (will retry next round): {}", label, ex.getMessage());
        }
        return total;
    }
}
