package com.okexalpha.service.backfill;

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
 * <p>全市场 K 线滚动补齐（market sweep）：按固定周期把「全池 SWAP」的中短周期 K 线尾巴补一遍。</p>
 *
 * <p>为什么需要它（2026-12-12 实测的缺口根因）：</p>
 * <ol>
 *   <li>{@link IncrementalSyncService} 每轮只处理 {@code okx.sync.incremental.max-inst-ids} 个品种
 *       （默认 20，按 24h 成交额排名）并强制并入有持仓/机器人的「关注币种」。三个多月下来，
 *       全池 555 个永续里只有约 130 个的 5m/1m 会持续刷新，其余 400 多个停在最后一次人工补拉的时点
 *       （实测 1m/5m 近 24h 只有 126 币、15m/1H 只有 14 币新鲜）。</li>
 *   <li>{@link DailyDataRefreshService} 只兜 4H/1D 与资金费率，补不到 5m/15m/1H 这一层。</li>
 *   <li>结果：任何一个「不在 top-20、也没持仓」的币都无法做近期回测，选币与健康度判断全部失真。</li>
 * </ol>
 *
 * <p>做法：每轮提交一个普通 K 线补拉作业（{@code instType=SWAP} + 固定 bars + 回看窗口），
 * 复用 {@code coverage-skip} 的缺口计算——已覆盖的区间不会重复拉上游，所以即使回看窗口大于间隔
 * （默认 8h 回看 / 6h 间隔）也只会补真正缺的那几根。作业内部的 task 去重（同一 inst+bar 已有
 * 在途任务时跳过）保证与增量同步、人工补拉不会互相打架。</p>
 *
 * <p>成本（555 品种 × 5 周期 × 每次约 1 页）：一轮约 2.7k 次上游请求、40 万行以内的增量，
 * 6 小时一次，远低于增量同步自身的配额占用。异常只落 lastNote，绝不抛给调度器。</p>
 */
@Service
public class MarketSweepService {

    private static final Logger log = LoggerFactory.getLogger(MarketSweepService.class);

    private final BackfillService backfillService;
    private final boolean enabled;
    private final long intervalMs;
    private final long lookbackMs;
    private final String instType;
    private final List<String> bars;
    private final List<String> klineTypes;
    private final LongSupplier nowMs;

    private final AtomicBoolean running = new AtomicBoolean();

    private volatile Long lastRunAtMs;
    private volatile Long lastJobId;
    private volatile Integer lastTaskTotal;
    private volatile String lastNote = "尚未运行";

    @Autowired
    public MarketSweepService(BackfillService backfillService,
            @Value("${okx.sync.market-sweep.enabled:true}") boolean enabled,
            @Value("${okx.sync.market-sweep.interval-ms:21600000}") long intervalMs,
            @Value("${okx.sync.market-sweep.lookback-ms:28800000}") long lookbackMs,
            @Value("${okx.sync.market-sweep.inst-type:SWAP}") String instType,
            @Value("${okx.sync.market-sweep.bars:5m,15m,1H,4H,1D}") List<String> bars,
            @Value("${okx.sync.market-sweep.kline-types:CANDLE}") List<String> klineTypes) {
        this(backfillService, enabled, intervalMs, lookbackMs, instType, bars, klineTypes,
                System::currentTimeMillis);
    }

    /** 测试用：可注入时钟。 */
    MarketSweepService(BackfillService backfillService, boolean enabled, long intervalMs, long lookbackMs,
            String instType, List<String> bars, List<String> klineTypes, LongSupplier nowMs) {
        this.backfillService = backfillService;
        this.enabled = enabled;
        this.intervalMs = Math.max(60_000L, intervalMs);
        this.lookbackMs = Math.max(60_000L, lookbackMs);
        this.instType = instType;
        this.bars = List.copyOf(bars);
        this.klineTypes = List.copyOf(klineTypes);
        this.nowMs = nowMs;
    }

    /** 调度入口：首轮延迟 5 分钟（避开启动迁移），之后 fixedDelay（上一轮跑完再等 interval）。 */
    @Scheduled(fixedDelayString = "${okx.sync.market-sweep.interval-ms:21600000}",
            initialDelayString = "${okx.sync.market-sweep.initial-delay-ms:300000}")
    public void scheduledRun() {
        if (!enabled) {
            return;
        }
        try {
            runOnce(false);
        } catch (RuntimeException ex) {
            lastRunAtMs = nowMs.getAsLong();
            lastNote = "全市场补齐失败：" + ex.getMessage();
            log.warn("全市场补齐失败：{}", ex.toString());
        }
    }

    /**
     * 跑一轮：提交一个覆盖全池 SWAP 的 K 线补拉作业。
     *
     * @param force true = 忽略「距上一轮不足 interval-ms」的判断（手动冒烟用；上游 task 去重仍生效）
     */
    public synchronized Result runOnce(boolean force) {
        long now = nowMs.getAsLong();
        if (!enabled) {
            return new Result(false, "disabled", null, null, lookbackMs,
                    "全市场补齐未启用（okx.sync.market-sweep.enabled=false）", now);
        }
        if (!running.compareAndSet(false, true)) {
            return new Result(false, "running", null, null, lookbackMs, "上一轮全市场补齐仍在执行，本次跳过", now);
        }
        try {
            Long last = lastRunAtMs;
            if (!force && last != null && now - last < intervalMs) {
                return new Result(false, "too-soon", lastJobId, lastTaskTotal, lookbackMs,
                        "距上一轮仅 " + ((now - last) / 60000L) + " 分钟（间隔 " + (intervalMs / 60000L) + " 分钟），跳过",
                        now);
            }
            long startMs = now - lookbackMs;
            try {
                BackfillService.JobSubmission sub = backfillService.submitKlines(new KlineBackfillRequest(
                        null, instType, null, bars, klineTypes, startMs, null, null));
                lastJobId = sub.jobId();
                lastTaskTotal = sub.taskTotal();
                lastRunAtMs = now;
                lastNote = "已提交 job " + sub.jobId() + "（" + sub.taskTotal() + " task，"
                        + String.join("/", bars) + " 回看 " + (lookbackMs / 3600000L) + "h）";
                log.info("全市场补齐：{}", lastNote);
                return new Result(true, null, sub.jobId(), sub.taskTotal(), lookbackMs, lastNote, now);
            } catch (ConflictException ex) {
                lastRunAtMs = now;
                lastNote = "任务已在途，本轮跳过：" + ex.getMessage();
                log.info("全市场补齐跳过：{}", ex.getMessage());
                return new Result(false, "conflict", null, null, lookbackMs, lastNote, now);
            }
        } finally {
            running.set(false);
        }
    }

    /** 状态（GET /api/v1/sync/market-sweep 用；不写库）。 */
    public Status status() {
        return new Status(enabled, intervalMs, lookbackMs, instType, List.copyOf(bars), List.copyOf(klineTypes),
                lastRunAtMs, lastJobId, lastTaskTotal, lastNote);
    }

    /** 一轮的结果；ran=false 时 skippedReason 说明原因。 */
    public record Result(boolean ran, String skippedReason, Long jobId, Integer taskTotal, long lookbackMs,
            String note, long atMs) {
    }

    public record Status(boolean enabled, long intervalMs, long lookbackMs, String instType, List<String> bars,
            List<String> klineTypes, Long lastRunAtMs, Long lastJobId, Integer lastTaskTotal, String lastNote) {
    }
}