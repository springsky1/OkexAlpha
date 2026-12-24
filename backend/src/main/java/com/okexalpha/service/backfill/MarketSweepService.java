package com.okexalpha.service.backfill;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.error.ConflictException;
import com.okexalpha.client.OkxApiClient;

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
    /** 按周期的回看表（bar -> ms）；未列出的周期回退 lookbackMs。 */
    private final Map<String, Long> lookbackMsByBar;
    private final String instType;
    private final List<String> bars;
    private final List<String> klineTypes;
    private final LongSupplier nowMs;
    /** 每次扫市前刷新 SWAP 在架品种：本地 okx_instrument 可能还留着 OKX 已下架的旧行。 */
    private final Supplier<Map<String, Boolean>> liveSwaps;

    private final AtomicBoolean running = new AtomicBoolean();

    private volatile Long lastRunAtMs;
    private volatile Long lastJobId;
    private volatile Integer lastTaskTotal;
    private volatile String lastNote = "尚未运行";

    @Autowired
    public MarketSweepService(BackfillService backfillService, OkxApiClient apiClient,
            @Value("${okx.sync.market-sweep.enabled:true}") boolean enabled,
            @Value("${okx.sync.market-sweep.interval-ms:21600000}") long intervalMs,
            @Value("${okx.sync.market-sweep.lookback-ms:28800000}") long lookbackMs,
            @Value("${okx.sync.market-sweep.lookback-ms-by-bar:}") String lookbackMsByBar,
            @Value("${okx.sync.market-sweep.inst-type:SWAP}") String instType,
            @Value("${okx.sync.market-sweep.bars:5m,15m,1H,4H,1D}") List<String> bars,
            @Value("${okx.sync.market-sweep.kline-types:CANDLE}") List<String> klineTypes) {
        this(backfillService, enabled, intervalMs, lookbackMs, parseBarMsMap(lookbackMsByBar), instType, bars,
                klineTypes, System::currentTimeMillis, () -> refreshLiveSwaps(apiClient));
    }

    /** 解析 "1m:604800000,5m:1209600000" 形式的按周期回看表；非法项忽略并 warn。 */
    static Map<String, Long> parseBarMsMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        Map<String, Long> out = new LinkedHashMap<>();
        for (String part : raw.split(",")) {
            String[] kv = part.split(":", 2);
            if (kv.length != 2) {
                continue;
            }
            String bar = kv[0].trim();
            try {
                long ms = Long.parseLong(kv[1].trim());
                if (!bar.isEmpty() && ms > 0L) {
                    out.put(bar, ms);
                }
            } catch (NumberFormatException ex) {
                log.warn("market-sweep.lookback-ms-by-bar 忽略非法项：{}", part);
            }
        }
        return Map.copyOf(out);
    }

    /** 测试用：可注入时钟与在架品种来源。 */
    MarketSweepService(BackfillService backfillService, boolean enabled, long intervalMs, long lookbackMs,
            String instType, List<String> bars, List<String> klineTypes, LongSupplier nowMs) {
        this(backfillService, enabled, intervalMs, lookbackMs, Map.of(), instType, bars, klineTypes, nowMs, Map::of);
    }

    MarketSweepService(BackfillService backfillService, boolean enabled, long intervalMs, long lookbackMs,
            String instType, List<String> bars, List<String> klineTypes, LongSupplier nowMs,
            Supplier<Map<String, Boolean>> liveSwaps) {
        this(backfillService, enabled, intervalMs, lookbackMs, Map.of(), instType, bars, klineTypes, nowMs, liveSwaps);
    }

    /** 测试用：带按周期回看表。 */
    MarketSweepService(BackfillService backfillService, boolean enabled, long intervalMs, long lookbackMs,
            Map<String, Long> lookbackMsByBar, String instType, List<String> bars, List<String> klineTypes,
            LongSupplier nowMs, Supplier<Map<String, Boolean>> liveSwaps) {
        this.backfillService = backfillService;
        this.enabled = enabled;
        this.intervalMs = Math.max(60_000L, intervalMs);
        this.lookbackMs = Math.max(60_000L, lookbackMs);
        this.lookbackMsByBar = lookbackMsByBar == null ? Map.of() : Map.copyOf(lookbackMsByBar);
        this.instType = instType;
        this.bars = List.copyOf(bars);
        this.klineTypes = List.copyOf(klineTypes);
        this.nowMs = nowMs;
        this.liveSwaps = liveSwaps;
    }

    /** 实时查询 OKX 的 SWAP 品种表：没有 state 的也视为在架（与 okx_instrument 的 live 口径一致）。 */
    private static Map<String, Boolean> refreshLiveSwaps(OkxApiClient apiClient) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        try {
            for (var node : apiClient.getInstruments("SWAP", null)) {
                String instId = node == null ? null : node.path("instId").asString("");
                String state = node == null ? null : node.path("state").asString("");
                if (instId != null && !instId.isBlank()) {
                    out.put(instId.trim(), state == null || state.isBlank() || "live".equalsIgnoreCase(state));
                }
            }
        } catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(MarketSweepService.class)
                    .warn("刷新 SWAP 品种清单失败，按本地清单继续扫市：{}", ex.toString());
        }
        return out;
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
            // 扫市前先对一遍实时 SWAP 清单：本地 okx_instrument 里的已下架品种（如 PNUT/RVN/SOPH）
            // 不应该再变成 51001 失败任务。刷新失败时退回本地清单（liveSwaps 为空）。
            Map<String, Boolean> live = liveSwaps == null ? Map.of() : liveSwaps.get();
            List<String> instIds = null;
            if (live != null && !live.isEmpty()) {
                instIds = live.entrySet().stream().filter(e -> Boolean.TRUE.equals(e.getValue()))
                        .map(Map.Entry::getKey).sorted().toList();
                if (instIds.isEmpty()) {
                    lastRunAtMs = now;
                    lastNote = "实时 SWAP 品种清单为空，本轮不提交";
                    lastJobId = null;
                    lastTaskTotal = 0;
                    log.warn("全市场补齐：实时 SWAP 品种清单为空，本轮不提交");
                    return new Result(false, "no-instruments", null, 0, lookbackMs, lastNote, now);
                }
            }
            List<Long> jobIds = new ArrayList<>();
            int submittedTasks = 0;
            int conflicts = 0;
            // Each bar/type is submitted separately so a full SWAP universe stays below the per-job task cap.
            for (String bar : bars) {
                long startMs = now - lookbackFor(bar);
                for (String klineType : klineTypes) {
                    try {
                        // Keep planner expansion local: the remote exchange list may contain a newly listed
                        // instrument that has not reached okx_instrument yet. The next instruments sync will
                        // make it eligible without allowing one transient catalog race to abort the sweep.
                        BackfillService.JobSubmission sub = backfillService.submitKlines(new KlineBackfillRequest(
                                null, instType, null, List.of(bar), List.of(klineType), startMs, null, null));
                        jobIds.add(sub.jobId());
                        submittedTasks += sub.taskTotal();
                    } catch (ConflictException ex) {
                        conflicts++;
                        log.info("全市场补齐 {} {} 跳过（已有在途任务）：{}", klineType, bar, ex.getMessage());
                    }
                }
            }
            lastRunAtMs = now;
            if (jobIds.isEmpty()) {
                lastNote = "任务已在途，本轮跳过 " + conflicts + " 个周期/类型组合";
                log.info("全市场补齐跳过：{}", lastNote);
                return new Result(false, "conflict", null, null, lookbackMs, lastNote, now);
            }
            lastJobId = jobIds.get(jobIds.size() - 1);
            lastTaskTotal = submittedTasks;
            lastNote = "已提交 " + jobIds.size() + " 个 job、" + submittedTasks + " task（"
                    + String.join("/", bars) + " × " + String.join("/", klineTypes)
                    + "，回看 " + lookbackSummary() + "）"
                    + (conflicts > 0 ? "，跳过 " + conflicts + " 个已有在途组合" : "");
            log.info("全市场补齐：{}", lastNote);
            return new Result(true, null, lastJobId, submittedTasks, lookbackMs, lastNote, now);
        } finally {
            running.set(false);
        }
    }

    private long lookbackFor(String bar) {
        Long perBar = lookbackMsByBar.get(bar);
        return Math.max(60_000L, perBar != null && perBar > 0L ? perBar : lookbackMs);
    }

    private String lookbackSummary() {
        if (lookbackMsByBar.isEmpty()) {
            return (lookbackMs / 3600000L) + "h";
        }
        return bars.stream().map(b -> b + ":" + (lookbackFor(b) / 3600000L) + "h")
                .collect(java.util.stream.Collectors.joining("/"));
    }

    /** 状态（GET /api/v1/sync/market-sweep 用；不写库）。 */
    public Status status() {
        return new Status(enabled, intervalMs, lookbackMs, instType, List.copyOf(bars), List.copyOf(klineTypes),
                lookbackMsByBar, lastRunAtMs, lastJobId, lastTaskTotal, lastNote);
    }

    /** 一轮的结果；ran=false 时 skippedReason 说明原因。 */
    public record Result(boolean ran, String skippedReason, Long jobId, Integer taskTotal, long lookbackMs,
            String note, long atMs) {
    }

    public record Status(boolean enabled, long intervalMs, long lookbackMs, String instType, List<String> bars,
            List<String> klineTypes, Map<String, Long> lookbackMsByBar, Long lastRunAtMs, Long lastJobId,
            Integer lastTaskTotal, String lastNote) {
    }
}