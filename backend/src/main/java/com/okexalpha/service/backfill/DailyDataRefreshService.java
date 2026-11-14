package com.okexalpha.service.backfill;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.error.ConflictException;

/**
 * <p>每日数据保鲜：固定时刻补拉资金费率与 4H/1D K 线的尾巴。</p>
 *
 * <p>为什么需要它（方案 docs/MARTINGALE-STRATEGY-SPEC.md §9.4 的根因）：</p>
 * <ol>
 *   <li>{@link IncrementalSyncService} 只处理 DataType.KLINE，而 FUNDING_RATE 必须走
 *       /backfill/funding-rates —— 没有任何定时任务覆盖它，不补就停在最后一次人工补拉的时间；</li>
 *   <li>4H/1D 在 2026-11-14 之前不在 okx.sync.incremental.bars 里（已修），但增量每轮只取
 *       max-inst-ids 个品种，长周期品种容易轮不到，这里按全池再兜一次；</li>
 *   <li>OKX 的 history-funding-rate 保留期约 96 天（2026-11-14 实测：BTC 07-27 之前写 0 行），
 *       漏跑一天就少一天，日频兜底比事后补救便宜。</li>
 * </ol>
 *
 * <p>幂等：以 Asia/Shanghai 的自然日为单位，同一交易日只跑一次；定时入口吞掉所有异常只写
 * lastNote（否则调度器会静默停掉），手动入口把异常抛给全局异常映射。</p>
 */
@Service
public class DailyDataRefreshService {

    private static final Logger log = LoggerFactory.getLogger(DailyDataRefreshService.class);

    /** 结算点与交易日都按交易所主时区口径（OKX 资金费率 00:00/08:00/16:00 UTC 结算）。 */
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final long DAY_MS = 86_400_000L;

    private final BackfillService backfillService;
    private final boolean enabled;
    private final int fundingLookbackDays;
    private final int klineLookbackDays;
    private final List<String> klineBars;
    private final LongSupplier nowMs;

    private final AtomicBoolean running = new AtomicBoolean();

    /** 最近一次成功提交的交易日（Asia/Shanghai）；同日重复触发直接跳过。 */
    private volatile LocalDate lastRunDate;
    private volatile Long lastRunAtMs;
    private volatile String lastNote = "尚未运行";

    @Autowired
    public DailyDataRefreshService(BackfillService backfillService,
            @Value("${okx.sync.daily-refresh.enabled:true}") boolean enabled,
            @Value("${okx.sync.daily-refresh.funding-lookback-days:2}") int fundingLookbackDays,
            @Value("${okx.sync.daily-refresh.kline-lookback-days:3}") int klineLookbackDays,
            @Value("${okx.sync.daily-refresh.kline-bars:4H,1D}") List<String> klineBars) {
        this(backfillService, enabled, fundingLookbackDays, klineLookbackDays, klineBars,
                System::currentTimeMillis);
    }

    /** 测试用：可注入时钟，避免依赖真实时间。 */
    DailyDataRefreshService(BackfillService backfillService, boolean enabled, int fundingLookbackDays,
            int klineLookbackDays, List<String> klineBars, LongSupplier nowMs) {
        this.backfillService = backfillService;
        this.enabled = enabled;
        this.fundingLookbackDays = Math.max(1, fundingLookbackDays);
        this.klineLookbackDays = Math.max(1, klineLookbackDays);
        this.klineBars = List.copyOf(klineBars);
        this.nowMs = nowMs;
    }

    /**
     * 调度入口：默认 08:05 Asia/Shanghai（00:05 UTC，当天首个结算点之后、daily-batch 08:30 之前）。
     * 异常只落 lastNote，绝不抛出。
     */
    @Scheduled(cron = "${okx.sync.daily-refresh.cron:0 5 8 * * *}", zone = "Asia/Shanghai")
    public void scheduledRun() {
        if (!enabled) {
            return;
        }
        try {
            runOnce(false);
        } catch (RuntimeException ex) {
            lastRunAtMs = nowMs.getAsLong();
            lastNote = "每日数据保鲜失败：" + ex.getMessage();
            log.warn("每日数据保鲜失败：{}", ex.toString());
        }
    }

    /**
     * 跑一次：先资金费率、再 4H/1D K 线，各自独立提交，一个失败不影响另一个。
     *
     * @param force true = 忽略「今日已跑」的幂等判断（手动冒烟用；上游 task 去重仍然生效）
     */
    public synchronized Result runOnce(boolean force) {
        long now = nowMs.getAsLong();
        LocalDate today = Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate();
        if (!enabled) {
            return new Result(false, "disabled", today.toString(), null, null, null, null,
                    "每日数据保鲜未启用（okx.sync.daily-refresh.enabled=false）", now);
        }
        if (!running.compareAndSet(false, true)) {
            return new Result(false, "running", today.toString(), null, null, null, null,
                    "上一轮每日数据保鲜仍在执行，本次跳过", now);
        }
        try {
            if (!force && today.equals(lastRunDate)) {
                return new Result(false, "already-ran", today.toString(), null, null, null, null,
                        "今天（" + today + "）已经补过，跳过", now);
            }
            Long fundingJobId = null;
            Integer fundingTasks = null;
            Long klineJobId = null;
            Integer klineTasks = null;
            StringBuilder note = new StringBuilder();

            // 1) 资金费率：增量同步不覆盖 DataType.FUNDING_RATE，这里每天兜一次
            try {
                BackfillService.JobSubmission sub = backfillService.submitFundingRate(
                        new FundingBackfillRequest(null, "SWAP", now - fundingLookbackDays * DAY_MS, null));
                fundingJobId = sub.jobId();
                fundingTasks = sub.taskTotal();
                note.append("资金费率 job ").append(sub.jobId()).append("（").append(sub.taskTotal()).append(" task）");
            } catch (ConflictException ex) {
                note.append("资金费率已在跑：").append(ex.getMessage());
            }

            // 2) 4H/1D K 线：尾部重拉窗口，覆盖增量轮空/失败留下的缝
            try {
                BackfillService.JobSubmission sub = backfillService.submitKlines(new KlineBackfillRequest(
                        null, "SWAP", null, klineBars, List.of("CANDLE"),
                        now - klineLookbackDays * DAY_MS, null, null));
                klineJobId = sub.jobId();
                klineTasks = sub.taskTotal();
                if (note.length() > 0) {
                    note.append("；");
                }
                note.append("K 线 ").append(String.join("/", klineBars)).append(" job ").append(sub.jobId())
                        .append("（").append(sub.taskTotal()).append(" task）");
            } catch (ConflictException ex) {
                if (note.length() > 0) {
                    note.append("；");
                }
                note.append("K 线已在跑：").append(ex.getMessage());
            }

            lastRunDate = today;
            lastRunAtMs = now;
            lastNote = "已提交 " + note;
            log.info("每日数据保鲜：{}", lastNote);
            return new Result(true, null, today.toString(), fundingJobId, fundingTasks, klineJobId, klineTasks,
                    lastNote, now);
        } finally {
            running.set(false);
        }
    }

    /** 状态（GET /api/v1/sync/daily-refresh 用；不写库）。 */
    public Status status() {
        LocalDate today = Instant.ofEpochMilli(nowMs.getAsLong()).atZone(ZONE).toLocalDate();
        return new Status(enabled, fundingLookbackDays, klineLookbackDays, List.copyOf(klineBars),
                lastRunDate == null ? null : lastRunDate.toString(), lastRunAtMs,
                lastRunDate != null && lastRunDate.equals(today), lastNote);
    }

    /** 一轮的结果；ran=false 时 skippedReason 说明原因。 */
    public record Result(boolean ran, String skippedReason, String tradeDate, Long fundingJobId,
            Integer fundingTasks, Long klineJobId, Integer klineTasks, String note, Long atMs) {
    }

    public record Status(boolean enabled, int fundingLookbackDays, int klineLookbackDays, List<String> klineBars,
            String lastRunDate, Long lastRunAtMs, boolean ranToday, String lastNote) {
    }
}
