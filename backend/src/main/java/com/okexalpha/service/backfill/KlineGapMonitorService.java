package com.okexalpha.service.backfill;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.okexalpha.domain.Bar;
import com.okexalpha.repository.KlineRepository;

/**
 * 窗口化 K 线缺口巡检：按固定间隔扫描最近 N 小时（默认 24h）内 live SWAP 各周期/类型的缺口，
 * 有缺口时打 WARN 并保留最近一次结果供接口读取。
 *
 * <p>与 {@code DataQualityService} 的全历史聚合不同，这里只扫一个短窗口，并且 SQL 用
 * bar/kline_type 等值与字面量 ts_ms 范围，保证 TimescaleDB 能裁剪 chunk 与压缩段；
 * 一次 24h 的 1m 扫描是 555×1440 行量级，秒级完成。</p>
 */
@Service
public class KlineGapMonitorService {

    private static final Logger log = LoggerFactory.getLogger(KlineGapMonitorService.class);

    private final KlineRepository klineRepository;
    private final boolean enabled;
    private final long hours;
    private final List<String> bars;
    private final List<String> klineTypes;

    private volatile ScanStatus lastScan;

    @Autowired
    public KlineGapMonitorService(KlineRepository klineRepository,
            @Value("${okx.sync.gap-monitor.enabled:true}") boolean enabled,
            @Value("${okx.sync.gap-monitor.hours:24}") long hours,
            @Value("${okx.sync.gap-monitor.bars:1m,5m,15m,1H,4H,1D}") List<String> bars,
            @Value("${okx.sync.gap-monitor.kline-types:CANDLE,MARK}") List<String> klineTypes) {
        this.klineRepository = klineRepository;
        this.enabled = enabled;
        this.hours = Math.max(1L, Math.min(1488L, hours));
        this.bars = List.copyOf(bars);
        this.klineTypes = List.copyOf(klineTypes);
    }

    /** 调度入口：扫最近 hours 小时，有缺口只记 WARN，不抛给调度器。 */
    @Scheduled(fixedDelayString = "${okx.sync.gap-monitor.interval-ms:1800000}",
            initialDelayString = "${okx.sync.gap-monitor.initial-delay-ms:600000}")
    public void scheduledRun() {
        if (!enabled) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            runScan(now);
        } catch (RuntimeException ex) {
            log.warn("K线缺口巡检失败：{}", ex.toString());
        }
    }

    /** 以 now 为终点扫最近 hours 小时，结果写入 lastScan 并返回。 */
    public ScanStatus runScan(long now) {
        long fromMs = now - hours * 3_600_000L;
        Map<String, BarReport> reports = new LinkedHashMap<>();
        int combosWithGaps = 0;
        for (String bar : bars) {
            for (String klineType : klineTypes) {
                BarReport report = scan(bar, klineType, fromMs, now, 10);
                reports.put(klineType + " " + bar, report);
                if (report.gaps() > 0) {
                    combosWithGaps++;
                    log.warn("K线缺口巡检：{} {} 近{}h 缺口 {} 段 / {} 币 / 缺 {} 根，最新 {}，最大 {}",
                            klineType, bar, hours, report.gaps(), report.coins(), report.missed(),
                            report.latestTs(), report.worst().isEmpty() ? "-" : report.worst().get(0));
                }
            }
        }
        ScanStatus status = new ScanStatus(now, fromMs, hours, combosWithGaps, reports);
        lastScan = status;
        return status;
    }

    /** 即时扫描某个 (klineType, bar) 在 [fromMs, toMs] 的缺口，live SWAP 口径。 */
    public BarReport scan(String bar, String klineType, long fromMs, long toMs, int limit) {
        long intervalMs = Bar.fromCode(bar).intervalMs();
        List<KlineRepository.GapSegment> segments = klineRepository.gapsInWindow(klineType, bar, fromMs, toMs,
                intervalMs, true);
        Set<String> coins = new HashSet<>();
        long missed = 0L;
        for (KlineRepository.GapSegment s : segments) {
            coins.add(s.instId());
            missed += Math.max(0L, s.missed());
        }
        List<GapView> worst = new ArrayList<>();
        int top = Math.max(1, limit);
        segments.stream()
                .sorted(Comparator.comparingLong(KlineRepository.GapSegment::missed).reversed()
                        .thenComparing(KlineRepository.GapSegment::instId))
                .limit(top)
                .forEach(s -> worst.add(new GapView(s.instId(), s.prevTs(), s.ts(), s.missed(),
                        s.prevTs() + intervalMs, s.ts() - intervalMs)));
        Long latestTs = klineRepository.latestTsInWindow(klineType, bar, fromMs, toMs, true);
        return new BarReport(bar, klineType, fromMs, toMs, segments.size(), coins.size(), missed, latestTs, worst);
    }

    /** 最近一次定时巡检结果；尚未跑过时为 null。 */
    public ScanStatus lastScan() {
        return lastScan;
    }

    public boolean enabled() {
        return enabled;
    }

    public long hours() {
        return hours;
    }

    public List<String> bars() {
        return bars;
    }

    public List<String> klineTypes() {
        return klineTypes;
    }

    public record GapView(String instId, long prevTs, long ts, long missed, long gapFrom, long gapTo) {
    }

    public record BarReport(String bar, String klineType, long fromMs, long toMs, int gaps, int coins,
            long missed, Long latestTs, List<GapView> worst) {
    }

    public record ScanStatus(long scannedAt, long fromMs, long hours, int combosWithGaps,
            Map<String, BarReport> reports) {
    }
}
