package com.okexalpha.service.strategy.screener;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.Bar;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.InstrumentRow;
import com.okexalpha.domain.KlineType;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;
import com.okexalpha.repository.CoinProfileRepository;
import com.okexalpha.repository.InstrumentRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.repository.MinOrderRepository;
import com.okexalpha.repository.ScreenSnapshotRepository;
import com.okexalpha.service.strategy.DataQualityService;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * 「筛选」半步的编排：取池 → 凑候选 → 打分 → 落快照 → 下发信号。
 *
 * <p>一轮筛选是<b>只读 + 只写自己的三张表</b>，不碰策略表、不碰影子账本：筛选结果就算很差，
 * 也只是坐在 okx_screen_row 里，不会影响任何正在跑的东西。</p>
 *
 * <p>为什么一轮只查四类数据：池子里的币逐个查画像 / 覆盖率 / 最小开仓会变成 N 次往返
 * （N 通常是 200+），所以这里全部走批量接口——{@code latestAll} / {@code findAllTradable} /
 * {@code coverageAll}，一次查询拿全池。</p>
 */
@Service
public class ScreenerService {

    private static final Logger log = LoggerFactory.getLogger(ScreenerService.class);

    /** 覆盖率统计窗口：过去 30 天。 */
    private static final long COVERAGE_WINDOW_MS = 30L * 24L * 3600_000L;

    private final ScreenSnapshotRepository snapshotRepository;
    private final InstrumentRepository instrumentRepository;
    private final CoinProfileRepository coinProfileRepository;
    private final MinOrderRepository minOrderRepository;
    private final KlineRepository klineRepository;
    private final ScreenScorer scorer;
    private final EntrySignalService entrySignalService;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public ScreenerService(ScreenSnapshotRepository snapshotRepository, InstrumentRepository instrumentRepository,
                           CoinProfileRepository coinProfileRepository, MinOrderRepository minOrderRepository,
                           KlineRepository klineRepository, ScreenScorer scorer,
                           EntrySignalService entrySignalService, OkxProperties properties,
                           ObjectMapper objectMapper) {
        this(snapshotRepository, instrumentRepository, coinProfileRepository, minOrderRepository, klineRepository,
                scorer, entrySignalService, properties, objectMapper, Clock.systemUTC());
    }

    public ScreenerService(ScreenSnapshotRepository snapshotRepository, InstrumentRepository instrumentRepository,
                           CoinProfileRepository coinProfileRepository, MinOrderRepository minOrderRepository,
                           KlineRepository klineRepository, ScreenScorer scorer,
                           EntrySignalService entrySignalService, OkxProperties properties,
                           ObjectMapper objectMapper, Clock clock) {
        this.snapshotRepository = snapshotRepository;
        this.instrumentRepository = instrumentRepository;
        this.coinProfileRepository = coinProfileRepository;
        this.minOrderRepository = minOrderRepository;
        this.klineRepository = klineRepository;
        this.scorer = scorer;
        this.entrySignalService = entrySignalService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** 一轮筛选的结果：快照 + 本轮下发的信号。 */
    public record RunResult(ScreenSnapshotRow snapshot, List<ScreenRow> rows, List<EntrySignalRow> signals,
                            long elapsedMs) {

        public int passedCount() {
            return snapshot == null ? 0 : snapshot.passedCount();
        }
    }

    /**
     * 跑一轮筛选：按配置的 top-n / 权重 / 阈值打分落库，再为通过者下发信号。
     *
     * <p>不走 {@code enabled} 开关：开关只管定时器，手动 {@code POST /run} 永远能跑，
     * 否则第一次上线想先看一眼结果都得先改 yml。</p>
     */
    public RunResult runOnce(String trigger) {
        long started = clock.millis();
        OkxProperties.Strategy.Screener cfg = screenerConfig();
        List<InstrumentRow> universe = instrumentRepository.findLiveUsdtSwaps();
        Map<String, MinOrderRow> minOrders = minOrderRepository.findAllTradable();
        List<String> instIds = universe == null ? List.of() : universe.stream().map(InstrumentRow::instId).toList();
        Map<String, CoinProfile> profiles = instIds.isEmpty() ? Map.of()
                : coinProfileRepository.latestAll(instIds);
        Map<String, KlineRepository.Coverage> coverages = instIds.isEmpty() ? Map.of()
                : klineRepository.coverageAll(KlineType.CANDLE.name(), Bar.H1.code(),
                        started - COVERAGE_WINDOW_MS, started);
        List<ScreenScorer.Candidate> candidates = new ArrayList<>();
        if (universe != null) {
            for (InstrumentRow inst : universe) {
                MinOrderRow minOrder = minOrders.get(inst.instId());
                double maxLever = inst.lever() == null ? 0d : inst.lever().doubleValue();
                boolean tradable = minOrder != null && ShadowEngine.usable(minOrder);
                KlineRepository.Coverage coverage = coverages.get(inst.instId());
                candidates.add(new ScreenScorer.Candidate(inst.instId(), inst.listTimeMs(), maxLever, tradable,
                        profiles.get(inst.instId()), coveragePct(coverage, inst.listTimeMs(), started)));
            }
        }
        List<ScreenScorer.Scored> scored = scorer.score(candidates, ScreenScorer.Params.defaults(),
                weights(cfg), started);
        List<ScreenRow> rows = toRows(scored);
        int passed = (int) rows.stream().filter(ScreenRow::passed).count();
        List<ScreenRow> passedRows = rows.stream().filter(ScreenRow::passed)
                .sorted(Comparator.comparing(ScreenRow::rank, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        String runId = "SCR-" + started + "-" + UUID.randomUUID().toString().substring(0, 8);
        ScreenSnapshotRow snapshot = new ScreenSnapshotRow(0L, runId, started, instIds.size(), passed,
                rows.size() - passed, weightsJson(cfg), paramsJson(cfg));
        long snapshotId = snapshotRepository.insert(snapshot);
        snapshotRepository.insertRows(snapshotId, rows);
        ScreenSnapshotRow saved = new ScreenSnapshotRow(snapshotId, snapshot.runId(), snapshot.createdAtMs(),
                snapshot.universeSize(), snapshot.passedCount(), snapshot.rejectedCount(), snapshot.weightsJson(),
                snapshot.paramsJson());
        List<EntrySignalRow> signals = entrySignalService.emit(snapshotId, passedRows, EntrySignalRow.SIDE_LONG,
                cfg.entryRule(), cfg.ttlMs(), cfg.topN());
        long elapsed = clock.millis() - started;
        log.info("screener: {} 池={} 通过={} 信号={} 耗时={}ms", trigger, saved.universeSize(),
                saved.passedCount(), signals.size(), elapsed);
        return new RunResult(saved, rows, signals, elapsed);
    }

    /** 最近一轮快照（没有则 empty，由控制器翻成 404 或空态）。 */
    public java.util.Optional<ScreenSnapshotRow> latestSnapshot() {
        return snapshotRepository.latest();
    }

    /** 指定快照的明细；passedOnly=true 只看通过者。 */
    public List<ScreenRow> rows(long snapshotId, boolean passedOnly, int limit) {
        return snapshotRepository.rows(snapshotId, passedOnly, limit);
    }

    /** 最近一轮的明细；passedOnly=true 只看通过者。 */
    public List<ScreenRow> latestRows(boolean passedOnly, int limit) {
        return snapshotRepository.latest()
                .map(snapshot -> snapshotRepository.rows(snapshot.id(), passedOnly, limit))
                .orElse(List.of());
    }

    /** 定时器：只有 enabled=true 才会真的跑。异常一律吞掉只记日志，别让一轮失败把调度线程打死。 */
    @Scheduled(fixedDelayString = "${okx.strategy.screener.interval-ms:300000}", initialDelayString = "60000")
    public void scheduledRun() {
        OkxProperties.Strategy.Screener cfg;
        try {
            cfg = screenerConfig();
        } catch (RuntimeException e) {
            log.warn("screener: 配置读取失败，跳过本轮：{}", e.getMessage());
            return;
        }
        if (!cfg.enabled()) {
            return;
        }
        try {
            runOnce("schedule");
        } catch (RuntimeException e) {
            log.warn("screener: 定时筛选失败：{}", e.getMessage(), e);
        }
    }

    /** 配置里的权重；缺省回落到 ScreenerDefaults（yml 里删掉整段也不会把权重变成 0）。 */
    private ScreenScorer.Weights weights(OkxProperties.Strategy.Screener cfg) {
        OkxProperties.Strategy.Screener.Weights w = cfg == null ? null : cfg.weights();
        if (w == null) {
            return ScreenScorer.Weights.defaults();
        }
        return new ScreenScorer.Weights(w.turnover(), w.spread(), w.exitImpact(), w.sigma(), w.bounce());
    }

    private OkxProperties.Strategy.Screener screenerConfig() {
        OkxProperties.Strategy strategy = properties.strategy();
        OkxProperties.Strategy.Screener cfg = strategy == null ? null : strategy.screener();
        if (cfg == null) {
            throw new IllegalStateException("okx.strategy.screener 配置缺失");
        }
        return cfg;
    }

    /** 覆盖率：复用 DataQualityService 的口径，起点考虑上线时间，避免新币被判成满覆盖。 */
    private static Double coveragePct(KlineRepository.Coverage coverage, Long listTimeMs, long nowMs) {
        if (coverage == null || coverage.minTs() == null || coverage.maxTs() == null) {
            return 0d;
        }
        // 窗口已经按「过去 30 天」切好，minTs/maxTs 就是实际有数据的首尾；expectedRows 由这两个点推出，
        // 所以上线不满 30 天的新币不会被当成缺数据（它的 minTs 本来就晚）。
        long intervalMs = Bar.H1.intervalMs();
        return DataQualityService.coveragePct(coverage.minTs(), coverage.maxTs(), coverage.rows(), intervalMs);
    }

    /** 打分结果落成明细行；components 用 JSON 存原文，前端按需展开。 */
    private List<ScreenRow> toRows(List<ScreenScorer.Scored> scored) {
        List<ScreenRow> rows = new ArrayList<>();
        if (scored == null) {
            return rows;
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        for (ScreenScorer.Scored s : scored) {
            rows.add(new ScreenRow(0L, 0L, s.instId(), s.score(), s.rank(), s.passed(), s.rejectCode(),
                    json(s.components() == null ? empty : s.components())));
        }
        return rows;
    }

    private String weightsJson(OkxProperties.Strategy.Screener cfg) {
        ScreenScorer.Weights w = weights(cfg);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("turnover", w.turnover());
        out.put("spread", w.spread());
        out.put("exitImpact", w.exitImpact());
        out.put("sigma", w.sigma());
        out.put("bounce", w.bounce());
        out.put("sum", w.sum());
        return json(out);
    }

    private String paramsJson(OkxProperties.Strategy.Screener cfg) {
        ScreenScorer.Params p = ScreenScorer.Params.defaults();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("minListDays", p.minListDays());
        out.put("minLever", p.minLever());
        out.put("maxSpreadBps", p.maxSpreadBps());
        out.put("minDepthRatio", p.minDepthRatio());
        out.put("minCoveragePct", p.minCoveragePct());
        out.put("maxProfileAgeMinutes", p.maxProfileAgeMinutes());
        out.put("topN", cfg.topN());
        out.put("entryRule", cfg.entryRule());
        out.put("ttlMs", cfg.ttlMs());
        return json(out);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (RuntimeException e) {
            log.warn("screener: JSON 序列化失败：{}", e.getMessage());
            return "{}";
        }
    }
}