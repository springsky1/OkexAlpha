package com.okexalpha.strategy.health;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.okexalpha.client.OkxApiClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.Bar;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.FundingRateRow;
import com.okexalpha.domain.InstrumentRow;
import com.okexalpha.domain.KlineRow;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.OpenInterestRow;
import com.okexalpha.domain.RatioRow;
import com.okexalpha.domain.RatioType;
import com.okexalpha.repository.CoinProfileRepository;
import com.okexalpha.repository.FundingRateRepository;
import com.okexalpha.repository.InstrumentRepository;
import com.okexalpha.repository.KlineRepository;
import com.okexalpha.repository.MinOrderRepository;
import com.okexalpha.repository.StatisticsRepository;
import com.okexalpha.service.strategy.MinOrderService;

/**
 * 按币画像服务：把「这个币自己的波动、流动性、样本量」算成一行 {@link CoinProfile}。
 *
 * <p>这是健康度 V3 的起点。所有下游规则（强平距离、止损距离、加仓层位、资金费、敞口上限）
 * 都从这一行取阈值；如果这一行是错的，后面全部规则一起错，而且错得很像对的——
 * 因为它会对每个币都给出一个「看起来合理」的数字。所以这里的取舍一律朝保守方向：</p>
 *
 * <ul>
 *   <li>缺数据 → null / {@code insufficient=true}，绝不填 0。</li>
 *   <li>盘口取不到 → 点差留空，由下游判 UNAVAILABLE，绝不填 0 点差。</li>
 *   <li>样本不足 → 用同分层中位波动与自身样本各半，并把 thresholdSource 标成 PEER。</li>
 * </ul>
 *
 * <p>它自身不做任何判定，只负责「把事实写准」。判定在 {@code CoinHealthRules} 里。</p>
 */
@Service
public class CoinProfileService {

    private static final Logger log = LoggerFactory.getLogger(CoinProfileService.class);

    /** 画像最短刷新间隔：单个币 15 分钟内不重复采集，避免盘口请求把限流吃光。 */
    static final long REFRESH_INTERVAL_MS = 15 * 60_000L;

    /** 1H K 线取多少根：30 天 × 24 = 720，多取 20% 抗缺口。 */
    static final int H1_BARS = 860;

    /** 1m K 线只用来算 ATR 与插针，取最近 1440 根（24 小时）足够，不必 30 天。 */
    static final int M1_BARS = 1440;

    /** 盘口采样档数与采样间隔：每 2 分钟采一次，24 小时约 720 个样本。 */
    static final int BOOK_LEVELS = 5;

    static final long BOOK_SAMPLE_INTERVAL_MS = 2 * 60_000L;

    /** 24 小时盘口样本上限，防止长时间运行后无界增长。 */
    static final int BOOK_SAMPLE_CAP = 900;

    /**
     * 单轮盘口采样的时间预算。
     *
     * <p>实测单个盘口请求偶尔会一直等到 read-timeout（20 秒）再乘上重试次数，50 个币一轮能拖到十几分钟，
     * 于是轮转位置以外的币长期采不到样本、规则恒为 UNKNOWN。给一轮设上限，超了就停，下一轮接着扫。</p>
     */
    static final long BOOK_SAMPLE_BUDGET_MS = 90_000L;

    /** 资金费率回看窗口。 */
    static final long FUNDING_LOOKBACK_MS = 90L * 24 * 3600 * 1000;

    /** 把自身样本与同类中位混成保守估计时，同类样本占的权重。 */
    static final double PEER_BLEND_WEIGHT = 0.5d;

    /** 有效样本天数门槛：低于它就该币不允许「只用自身数据」。 */
    static final int SELF_SAMPLE_MIN_DAYS = 30;

    /** 低于这个天数直接判不足（只能用同类兜底，连混合都不做）。 */
    static final int INSUFFICIENT_DAYS = 7;

    private final OkxApiClient client;
    private final KlineRepository klineRepository;
    private final FundingRateRepository fundingRateRepository;
    private final StatisticsRepository statisticsRepository;
    private final InstrumentRepository instrumentRepository;
    private final MinOrderRepository minOrderRepository;
    private final CoinProfileRepository coinProfileRepository;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /** 需要画像的币从这些来源汇合；新增来源只要实现 HealthTargetSource 即可，不必改本类。 */
    private final List<HealthTargetSource> targetSources;

    /**
     * instId → 最近的盘口点差样本（只存内存）。
     *
     * <p>它<b>被两处消费</b>：生成画像时算中位点差与 P99；体检每轮用 {@link #currentSpreadBps(String)}
     * 取「当前点差」判断流动性是否恶化。所以生成画像后<b>不能</b>清空样本窗口 ——
     * 清掉会让紧接着的那几轮体检拿到 null，把 POS_LIQUIDITY_DEGRADE 误判成 UNKNOWN。
     * 内存上限由 {@link BookSamples} 自己兜住（只留 24 小时、最多 900 个点）。</p>
     */
    private final Map<String, BookSamples> bookSamples = new ConcurrentHashMap<>();

    /** instId → 上次落库时刻，用于 15 分钟节流。 */
    private final Map<String, Long> lastProfileAt = new ConcurrentHashMap<>();

    /**
     * 盘口采样的轮转起点。
     *
     * <p>采样是一轮一轮扫全部候选币的。只要有一个币的盘口请求卡住（实测 JDK HttpClient 复用
     * 已被对方关闭的 keep-alive 连接时会一直等到 read-timeout，单次 20 秒 × 3 次重试 = 1 分钟），
     * 从固定位置开始扫就会让排在后面的币永远轮不到。所以每轮从上次结束的位置接着扫，
     * 并给整轮一个时间预算：超预算就停，下一轮继续，谁都饿不死。</p>
     */
    private final java.util.concurrent.atomic.AtomicInteger bookCursor = new java.util.concurrent.atomic.AtomicInteger();

    /** instId → 连续失败的采样次数（成功后清零），用于给卡住的币做退避。 */
    private final Map<String, Integer> bookFailures = new ConcurrentHashMap<>();

    /** 连续失败多少轮以内仍然每轮都试；超过后按倍数跳轮。 */
    static final int BOOK_FAILURE_MAX_SKIP = 4;

    @org.springframework.beans.factory.annotation.Autowired
    public CoinProfileService(OkxApiClient client,
            KlineRepository klineRepository,
            FundingRateRepository fundingRateRepository,
            StatisticsRepository statisticsRepository,
            InstrumentRepository instrumentRepository,
            MinOrderRepository minOrderRepository,
            CoinProfileRepository coinProfileRepository,
            OkxProperties properties,
            ObjectMapper objectMapper,
            List<HealthTargetSource> targetSources) {
        this(client, klineRepository, fundingRateRepository, statisticsRepository, instrumentRepository,
                minOrderRepository, coinProfileRepository, properties, objectMapper, targetSources,
                Clock.systemUTC());
    }

    CoinProfileService(OkxApiClient client,
            KlineRepository klineRepository,
            FundingRateRepository fundingRateRepository,
            StatisticsRepository statisticsRepository,
            InstrumentRepository instrumentRepository,
            MinOrderRepository minOrderRepository,
            CoinProfileRepository coinProfileRepository,
            OkxProperties properties,
            ObjectMapper objectMapper,
            List<HealthTargetSource> targetSources,
            Clock clock) {
        this.client = client;
        this.klineRepository = klineRepository;
        this.fundingRateRepository = fundingRateRepository;
        this.statisticsRepository = statisticsRepository;
        this.instrumentRepository = instrumentRepository;
        this.minOrderRepository = minOrderRepository;
        this.coinProfileRepository = coinProfileRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.targetSources = targetSources == null ? List.of() : List.copyOf(targetSources);
        this.clock = clock;
    }

    // ------------------------------------------------------------------ 调度入口

    /**
     * 周期刷新：只刷新「有持仓或有机器人」的币，以及它们的同类样本。
     *
     * <p>不给全市场 300+ 个 SWAP 都算画像：每个币要 860 根 1H + 1440 根 1m + 90 天资金费 + 盘口，
     * 全市场跑一遍会把限流吃满并让增量同步饿死。冷却池按 {@link #REFRESH_INTERVAL_MS} 节流。</p>
     */
    @Scheduled(fixedDelayString = "${okx.strategy.health.profile-interval-ms:300000}", initialDelayString = "60000")
    public void scheduledRefresh() {
        if (!properties.strategy().enabled()) {
            return;
        }
        try {
            List<String> instIds = candidateInstIds();
            if (instIds.isEmpty()) {
                return;
            }
            int refreshed = refresh(instIds);
            if (refreshed > 0) {
                log.info("coin profile refreshed: {} of {} candidates", refreshed, instIds.size());
            }
        } catch (RuntimeException ex) {
            log.warn("coin profile refresh failed: {}", ex.toString());
        }
    }

    /**
     * 采样盘口并滚动保留 24 小时点差样本。
     *
     * <p>点差必须靠采样，因为 OKX 没有历史盘口接口。采样频率取 2 分钟：
     * 一天 720 个点足够稳住中位数与 P99，又不会让 4 次/2 秒的盘口配额爆掉。</p>
     */
    @Scheduled(fixedDelayString = "${okx.strategy.health.book-sample-interval-ms:120000}",
            initialDelayString = "${okx.strategy.health.book-sample-initial-delay-ms:15000}")
    public void scheduledBookSample() {
        if (!properties.strategy().enabled()) {
            return;
        }
        try {
            sampleBooks(candidateInstIds(), BOOK_SAMPLE_BUDGET_MS);
        } catch (RuntimeException ex) {
            log.warn("book sampling failed: {}", ex.toString());
        }
    }

    /**
     * 按轮转顺序采盘口，最多花 {@code budgetMs} 毫秒。
     *
     * <p>不用「for 全部候选币」的原因见 {@link #bookCursor}：一次卡住就会让整轮不完整，
     * 排在后面的币永远采不到样本。轮转 + 预算保证任何单个币最多等一轮。</p>
     *
     * @return 本轮实际采样的币数
     */
    int sampleBooks(List<String> candidates, long budgetMs) {
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }
        int n = candidates.size();
        int start = Math.floorMod(bookCursor.get(), n);
        long deadline = clock.millis() + Math.max(1_000L, budgetMs);
        int sampled = 0;
        int lastIndex = start - 1;
        for (int k = 0; k < n; k++) {
            String instId = candidates.get((start + k) % n);
            lastIndex = (start + k) % n;
            if (skipDueToFailure(instId)) {
                continue;
            }
            sampleBookQuietly(instId);
            sampled++;
            if (clock.millis() >= deadline) {
                bookCursor.set((lastIndex + 1) % n);
                log.debug("book sampling budget {} ms exhausted after {} of {} instruments", budgetMs, sampled, n);
                return sampled;
            }
        }
        bookCursor.set((lastIndex + 1) % n);
        return sampled;
    }
    // ------------------------------------------------------------------ 对外查询

    /** 取该币最新画像；没有则返回 empty（下游必须按「无画像」处理，不能造一个默认值）。 */
    public Optional<CoinProfile> latest(String instId) {
        return coinProfileRepository.latest(instId);
    }

    /**
     * 该币最近一次盘口采样的点差（bps）。没有采样样本时返回 null。
     *
     * <p>体检每轮都要用「当前点差」判断流动性是否恶化，而采样是异步的（默认 2 分钟一次），
     * 所以这里返回的是最近一次采样值而不是实时拉盘口——体检不该为了一次判断跟行情抢配额。
     * 返回 null 表示「本币还没采到样本」，调用方必须按数据缺失处理，不能当成 0 点差。</p>
     */
    public Double currentSpreadBps(String instId) {
        if (instId == null || instId.isBlank()) {
            return null;
        }
        BookSamples samples = bookSamples.get(instId);
        if (samples == null) {
            return null;
        }
        Long ts = samples.lastTsMs();
        // 采样是异步的：样本一旦过旧，用「上一次采到的点差」判断「现在是否恶化」就是自欺。
        // 超过 3 个采样周期（默认 6 分钟）就当作没有当前值，让规则走 UNKNOWN 而不是拿旧值下结论。
        if (ts == null || clock.millis() - ts > 3L * BOOK_SAMPLE_INTERVAL_MS) {
            return null;
        }
        return samples.lastSpreadBps();
    }

    /** 批量取最新画像。 */
    public Map<String, CoinProfile> latestAll(List<String> instIds) {
        if (instIds == null || instIds.isEmpty()) {
            return Map.of();
        }
        return coinProfileRepository.latestAll(instIds);
    }

    /**
     * 该币画像是否已经旧到不能用于判定。
     *
     * <p>判据不是固定时长，而是「波动率尺度变了就作废」：画像超过 6 小时，
     * 或者最新 1H 收盘相对画像里的样本窗口末端偏离超过 5 个 sigma，都算过期。</p>
     */
    public boolean stale(CoinProfile profile, long nowMs) {
        if (profile == null) {
            return true;
        }
        long computedMs = profile.computedAt() == null ? 0L : profile.computedAt().toInstant().toEpochMilli();
        if (computedMs <= 0L || nowMs - computedMs > 6L * 3600_000L) {
            return true;
        }
        return profile.insufficient();
    }

    // ------------------------------------------------------------------ 刷新主流程

    /**
     * 刷新一批币的画像。
     *
     * @return 实际落库的币数（被节流跳过的不计）
     */
    public int refresh(List<String> instIds) {
        if (instIds == null || instIds.isEmpty()) {
            return 0;
        }
        long nowMs = clock.millis();
        List<CoinProfile> computed = new ArrayList<>();
        Map<String, String> tiers = new HashMap<>();
        for (String instId : new LinkedHashSet<>(instIds)) {
            if (throttled(instId, nowMs)) {
                continue;
            }
            try {
                Optional<CoinProfile> profile = compute(instId, nowMs);
                if (profile.isPresent()) {
                    computed.add(profile.get());
                    tiers.put(instId, profile.get().liqTier());
                }
            } catch (RuntimeException ex) {
                log.warn("coin profile compute failed for {}: {}", instId, ex.toString());
            }
        }
        if (computed.isEmpty()) {
            return 0;
        }
        // 同类收缩必须放到「整批都算完」之后：否则先算的币拿不到同批其他币的波动。
        List<CoinProfile> adjusted = applyPeerShrink(computed, tiers);
        int written = 0;
        for (CoinProfile profile : adjusted) {
            try {
                int version = coinProfileRepository.insert(profile);
                profile = profile.withVersion(version);
                lastProfileAt.put(profile.instId(), nowMs);
                written++;
            } catch (RuntimeException ex) {
                log.warn("coin profile insert failed for {}: {}", profile.instId(), ex.toString());
            }
        }
        return written;
    }

    /**
     * 样本不足的币用同类中位波动做保守收缩。
     *
     * <p>规则：自身样本 ≥30 天 → 完全信自己（SELF）。7~30 天 → 自身与同层中位各半（PEER）。
     * <30 天中不足 7 天 → 直接用同层中位并标 insufficient（只能是 WATCH）。
     * 同层没有足够样本时退回全批中位，再退 GlobalFallback（BTC/ETH 档的保守值）。</p>
     */
    List<CoinProfile> applyPeerShrink(List<CoinProfile> profiles, Map<String, String> tiers) {
        if (profiles.isEmpty()) {
            return profiles;
        }
        Map<String, List<Double>> byTier = new LinkedHashMap<>();
        List<Double> all = new ArrayList<>();
        for (CoinProfile p : profiles) {
            if (p.sigma1hPct() != null && p.sigma1hPct() > 0 && Double.isFinite(p.sigma1hPct())) {
                byTier.computeIfAbsent(tiers.getOrDefault(p.instId(), CoinProfile.TIER_C), k -> new ArrayList<>())
                        .add(p.sigma1hPct());
                all.add(p.sigma1hPct());
            }
        }
        List<CoinProfile> out = new ArrayList<>(profiles.size());
        for (CoinProfile p : profiles) {
            String tier = tiers.getOrDefault(p.instId(), CoinProfile.TIER_C);
            int days = p.sampleDays() == null ? 0 : p.sampleDays();
            if (days >= SELF_SAMPLE_MIN_DAYS) {
                out.add(p.withVolatility(p.sigma1hPct(), CoinProfile.SOURCE_SELF, false, p.quality()));
                continue;
            }
            Double peer = CoinProfileMath.medianOrNull(byTier.getOrDefault(tier, all));
            if (peer == null || !(peer > 0)) {
                peer = CoinProfileMath.medianOrNull(all);
            }
            if (peer == null || !(peer > 0)) {
                // 连同类都没有：保留自身值但标记为不可信，绝不编一个数出来。
                out.add(p.withVolatility(p.sigma1hPct(), CoinProfile.SOURCE_GLOBAL, days < INSUFFICIENT_DAYS,
                        CoinProfile.QUALITY_PARTIAL));
                continue;
            }
            if (days < INSUFFICIENT_DAYS) {
                out.add(p.withVolatility(peer, CoinProfile.SOURCE_PEER, true, CoinProfile.QUALITY_PARTIAL));
                continue;
            }
            Double own = (p.sigma1hPct() != null && p.sigma1hPct() > 0) ? p.sigma1hPct() : peer;
            double blended = own * (1d - PEER_BLEND_WEIGHT) + peer * PEER_BLEND_WEIGHT;
            out.add(p.withVolatility(blended, CoinProfile.SOURCE_PEER, false,
                    CoinProfile.QUALITY_PARTIAL.equals(p.quality()) ? CoinProfile.QUALITY_PARTIAL : CoinProfile.QUALITY_GOOD));
        }
        return out;
    }

    // ------------------------------------------------------------------ 单币计算

    /**
     * 单币画像计算。任一必需数据缺失都不抛异常，而是降级写空。
     *
     * <p>必需项只有合约规格（没有 ctVal 就什么都算不出来）；波动率、盘口、资金费都可以缺，
     * 缺了就在对应字段留空，由下游按 UNAVAILABLE 处理。</p>
     */
    public Optional<CoinProfile> compute(String instId, long nowMs) {
        InstrumentRow instrument = instrumentRepository.findById(instId);
        if (instrument == null) {
            // 没有合约规格就什么都算不出来：宁可不出画像，也不要出一个 ctVal 猜的画像。
            return Optional.empty();
        }
        Double ctVal = decimalOrNull(instrument.ctVal());
        Double lotSz = decimalOrNull(instrument.lotSz());
        Double minSz = decimalOrNull(instrument.minSz());
        Double maxLever = decimalOrNull(instrument.lever());

        MinOrderRow minOrder = minOrderRepository.findById(instId);
        Double perContractUsd = minOrder == null ? null : minOrder.notionalPerContractUsd();
        Double minNotionalUsd = minOrder == null ? null : minOrder.minNotionalUsd();

        long dayMs = 24L * 3600_000L;
        long window30dStart = nowMs - 30 * dayMs;

        List<KlineRow> h1 = klineRepository.query(instId, Bar.H1.code(), "CANDLE", window30dStart, nowMs,
                H1_BARS, false);
        List<KlineRow> h4 = klineRepository.query(instId, Bar.H4.code(), "CANDLE", nowMs - 60 * dayMs, nowMs,
                H1_BARS, false);
        List<KlineRow> m1 = klineRepository.query(instId, Bar.M1.code(), "CANDLE", nowMs - dayMs, nowMs,
                M1_BARS, false);

        double[] h1Closes = closes(h1);
        double[] h1Highs = doubles(h1, KlineRow::high);
        double[] h1Lows = doubles(h1, KlineRow::low);
        double[] m1Closes = closes(m1);
        double[] m1Highs = doubles(m1, KlineRow::high);
        double[] m1Lows = doubles(m1, KlineRow::low);

        Double sigma1hPct = finiteOrNull(CoinProfileMath.sigmaPct(h1Closes));
        Integer sampleDays = sampleDays(h1, nowMs);
        Double sigmaPctl = CoinProfileMath.sigmaPercentile(h1Closes, 24);
        Double atrPct1m = finiteOrNull(CoinProfileMath.atrPct(m1Highs, m1Lows, m1Closes));
        Integer jumps = CoinProfileMath.jumpCount(m1Closes);
        Double asym = CoinProfileMath.upDownAsym(h1Closes);
        String volRegime = CoinProfileMath.volRegime(sigmaPctl);

        double[] h4Closes = closes(h4);
        Double er30m = null;
        Double er4h = null;
        if (m1Closes.length > 31) {
            er30m = finiteOrNull(CoinProfileMath.efficiencyRatio(m1Closes, 30));
        }
        if (h4Closes.length > 2) {
            er4h = finiteOrNull(CoinProfileMath.efficiencyRatio(h4Closes, 2));
        } else if (h1Closes.length > 5) {
            er4h = finiteOrNull(CoinProfileMath.efficiencyRatio(h1Closes, 4));
        }
        Double bounce = finiteOrNull(CoinProfileMath.worstAdverseBouncePct(h1Highs, h1Lows));
        Long rangeP50 = sigma1hPct == null ? null
                : CoinProfileMath.rangeDurationP50Ms(h1Highs, h1Lows, sigma1hPct, Bar.H1.intervalMs());

        // 成交额：vol_ccy_quote 直接就是计价币成交额，24 小时累加即为 turnoverUsd24h。
        Double turnover = turnoverUsd(m1);
        String liqTier = CoinProfileMath.liquidityTier(turnover);

        BookSamples samples = bookSamples.get(instId);
        Double spreadMed = samples == null ? null : CoinProfileMath.medianOrNull(samples.spreadsBps());
        Double spreadP99 = samples == null ? null : CoinProfileMath.percentileOrNull(samples.spreadsBps(), 0.99);
        Double depthRatio = null;
        if (samples != null && samples.lastDepthUsd() != null && turnover != null && turnover > 0) {
            double perMinute = turnover / (24d * 60d);
            if (perMinute > 0) {
                depthRatio = samples.lastDepthUsd() / perMinute;
            }
        }

        // 资金费分位：90 天序列的 P50 / P95，全部来自该币自身的历史。
        List<FundingRateRow> funding = fundingRateRepository.query(instId, nowMs - FUNDING_LOOKBACK_MS, nowMs,
                1100, false);
        List<Double> fundingRates = new ArrayList<>(funding.size());
        for (FundingRateRow row : funding) {
            if (row.fundingRate() != null && Double.isFinite(row.fundingRate())) {
                fundingRates.add(row.fundingRate());
            }
        }
        Double fundingP50 = CoinProfileMath.medianOrNull(fundingRates);
        Double fundingP95 = CoinProfileMath.percentileOrNull(fundingRates, 0.95);

        Double oiChange = openInterestChangePct(instId, nowMs);
        Double lsPctl = longShortRatioPercentile(instId, nowMs);

        Double markVsLast = null;
        Double markVsCandle = null;
        Double markPx = latestClose(instId, Bar.M1.code(), "MARK");
        if (markPx != null && markPx > 0) {
            Double lastPx = m1Closes.length > 0 ? m1Closes[m1Closes.length - 1] : null;
            if (lastPx != null && lastPx > 0) {
                markVsLast = (markPx - lastPx) / lastPx * 10_000d;
            }
            if (m1Closes.length > 0 && m1Closes[m1Closes.length - 1] > 0) {
                double candleClose = m1Closes[m1Closes.length - 1];
                markVsCandle = (markPx - candleClose) / candleClose * 10_000d;
            }
        }

        Double exitImpact = exitImpactBps(samples, minNotionalUsd != null ? minNotionalUsd : perContractUsd);

        int days = sampleDays == null ? 0 : sampleDays;
        String thresholdSource = days >= SELF_SAMPLE_MIN_DAYS ? CoinProfile.SOURCE_SELF : CoinProfile.SOURCE_GLOBAL;
        boolean insufficient = days < INSUFFICIENT_DAYS;
        String quality = quality(sigma1hPct, turnover, spreadMed, days);

        Long windowStart = h1.isEmpty() ? null : h1.get(0).tsMs();
        Long windowEnd = h1.isEmpty() ? null : h1.get(h1.size() - 1).tsMs();

        String detail = buildDetail(h1.size(), m1.size(), h4.size(), funding.size(), samples,
                properties.strategy().health().effectiveHorizonHours());

        CoinProfile profile = new CoinProfile(instId, 0, OffsetDateTime.now(clock), windowStart, windowEnd,
                sigma1hPct, sigmaPctl, atrPct1m, jumps, asym, volRegime, er30m, er4h, bounce, rangeP50,
                spreadMed, spreadP99, turnover, liqTier, depthRatio, markVsLast, markVsCandle, exitImpact,
                fundingP50, fundingP95, oiChange, lsPctl, sampleDays, thresholdSource, insufficient,
                ctVal, lotSz, minSz, minNotionalUsd, maxLever, quality, detail);
        return Optional.of(profile);
    }

    // ------------------------------------------------------------------ 子计算

    /**
     * 24 小时成交额（USDT）。取 CANDLE 的 vol_ccy_quote 直接累加——
     * 这一列在 OKX 口径里就是「以计价币计的成交额」，不需要再乘价格。
     * MARK 行没有量，混进来只会把分母摊薄，所以只认 vol 非空的行。
     */
    static Double turnoverUsd(List<KlineRow> m1) {
        if (m1 == null || m1.isEmpty()) {
            return null;
        }
        double sum = 0d;
        int used = 0;
        for (KlineRow row : m1) {
            if (row.volCcyQuote() != null && Double.isFinite(row.volCcyQuote()) && row.volCcyQuote() >= 0) {
                sum += row.volCcyQuote();
                used++;
            }
        }
        return used == 0 ? null : sum;
    }

    /** 有效样本天数：窗口覆盖的实际跨度，而不是「根数 ÷ 24」。 */
    static Integer sampleDays(List<KlineRow> h1, long nowMs) {
        if (h1 == null || h1.size() < 2) {
            return 0;
        }
        long first = h1.get(0).tsMs();
        long last = h1.get(h1.size() - 1).tsMs();
        long span = last - first;
        if (span <= 0) {
            return 0;
        }
        int days = (int) Math.min(3650L, span / (24L * 3600_000L));
        // 只有 1 根也算 0 天：否则「刚上市 3 小时的币」会被当成 1 天样本，读起来像有数据。
        return days;
    }

    /** 持仓量 24 小时变化（%）：取该币 OI 序列首尾。 */
    Double openInterestChangePct(String instId, long nowMs) {
        try {
            List<OpenInterestRow> rows = statisticsRepository.queryOpenInterest(instId, nowMs - 24L * 3600_000L,
                    nowMs, 240, false);
            if (rows.size() < 2) {
                return null;
            }
            BigDecimal first = rows.get(0).oiUsd() == null ? rows.get(0).oi() : rows.get(0).oiUsd();
            BigDecimal last = rows.get(rows.size() - 1).oiUsd() == null ? rows.get(rows.size() - 1).oi()
                    : rows.get(rows.size() - 1).oiUsd();
            if (first == null || last == null || first.signum() <= 0) {
                return null;
            }
            return (last.doubleValue() - first.doubleValue()) / first.doubleValue() * 100d;
        } catch (RuntimeException ex) {
            log.debug("open interest change unavailable for {}: {}", instId, ex.toString());
            return null;
        }
    }

    /** 多空人数比在 90 天里的分位（0~1）。 */
    Double longShortRatioPercentile(String instId, long nowMs) {
        try {
            List<RatioRow> rows = statisticsRepository.queryRatios(RatioType.LSR_ACCOUNT_CONTRACT.name(), instId,
                    Bar.H1.code(), nowMs - FUNDING_LOOKBACK_MS, nowMs, 2200, false);
            if (rows.size() < 24) {
                return null;
            }
            List<Double> values = new ArrayList<>(rows.size());
            for (RatioRow row : rows) {
                if (row.longShortRatio() != null) {
                    values.add(row.longShortRatio().doubleValue());
                }
            }
            if (values.size() < 24) {
                return null;
            }
            return CoinProfileMath.rank(values, values.get(values.size() - 1));
        } catch (RuntimeException ex) {
            log.debug("long/short ratio unavailable for {}: {}", instId, ex.toString());
            return null;
        }
    }

    /**
     * 平仓冲击成本（bp）：用「持仓名义 ÷ 前 5 档深度」估算。
     *
     * <p>没有持仓时用最小下单名义代替，得到一个「这个币最低交易规模下的摩擦成本」，
     * 供下游判断「止损单会不会因为滑点反而亏更多」。</p>
     */
    Double exitImpactBps(BookSamples samples, Double referenceNotionalUsd) {
        if (samples == null || samples.lastDepthUsd() == null || !(samples.lastDepthUsd() > 0)) {
            return null;
        }
        Double notional = samples.lastNotionalUsd();
        if (notional == null || !(notional > 0)) {
            notional = referenceNotionalUsd;
        }
        if (notional == null || !(notional > 0)) {
            return null;
        }
        double ratio = notional / samples.lastDepthUsd();
        if (samples.lastSpreadBps() != null) {
            ratio = ratio + samples.lastSpreadBps() / 10_000d;
        }
        return ratio * 10_000d;
    }

    /**
     * 本地已同步的最近一根收盘价。
     *
     * <p>刻意不为此单独打行情接口：这个值只用于「标记价与成交价是否背离」的一致性检查，
     * 本地已同步的 K 线足够回答，而每个币每分钟多打一次 ticker 会挤占增量同步的配额。</p>
     */
    Double latestClose(String instId, String bar, String klineType) {
        try {
            List<KlineRow> rows = klineRepository.query(instId, bar, klineType, null, null, 1, true);
            if (rows.isEmpty()) {
                return null;
            }
            Double close = rows.get(0).close();
            return close != null && close > 0 && Double.isFinite(close) ? close : null;
        } catch (RuntimeException ex) {
            log.debug("latest close unavailable for {} {}: {}", klineType, instId, ex.toString());
            return null;
        }
    }

    private String quality(Double sigma1hPct, Double turnover, Double spreadMed, int days) {
        if (sigma1hPct == null || days < INSUFFICIENT_DAYS) {
            return CoinProfile.QUALITY_PARTIAL;
        }
        if (turnover == null || spreadMed == null) {
            return CoinProfile.QUALITY_PARTIAL;
        }
        return CoinProfile.QUALITY_GOOD;
    }

    private String buildDetail(int h1Bars, int m1Bars, int h4Bars, int fundingRows, BookSamples samples,
            double horizonHours) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("h1Bars", h1Bars);
            node.put("m1Bars", m1Bars);
            node.put("h4Bars", h4Bars);
            node.put("fundingRows", fundingRows);
            node.put("bookSamples", samples == null ? 0 : samples.size());
            node.put("horizonHours", horizonHours);
            return objectMapper.writeValueAsString(node);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 盘口采样

    /** 采一次盘口；失败只记 debug（盘口缺失是常态，不值得刷告警）。 */
    void sampleBookQuietly(String instId) {
        try {
            List<JsonNode> books = client.getBooks(instId, BOOK_LEVELS);
            if (books.isEmpty()) {
                return;
            }
            JsonNode book = books.get(0);
            double spread = CoinProfileMath.spreadBps(book);
            if (!Double.isFinite(spread)) {
                return;
            }
            Double ctVal = ctv(instId);
            double depth = CoinProfileMath.topDepthNotional(book, BOOK_LEVELS, ctVal == null ? 1d : ctVal);
            BookSamples samples = bookSamples.computeIfAbsent(instId, k -> new BookSamples());
            samples.add(clock.millis(), spread, Double.isFinite(depth) ? depth : null);
            bookFailures.remove(instId);
        } catch (RuntimeException ex) {
            // 失败退避：实测个别币的盘口请求会一直卡到 read-timeout（20 秒）× 重试次数，
            // 每轮都去撞它等于把这个币的采样预算全烧掉。失败的币冷却若干轮再来。
            int failures = bookFailures.merge(instId, 1, Integer::sum);
            log.debug("book sample failed for {} ({} in a row): {}", instId, failures, ex.toString());
        }
    }

    /**
     * 该币这一轮是否因为连败而跳过。
     *
     * <p>连续失败 n 次就跳过 n-1 轮（上限 {@link #BOOK_FAILURE_MAX_SKIP} 轮），一次成功即清零。
     * 这样卡住的币会自己退到队尾，不会每轮都把整轮预算吃光。</p>
     */
    boolean skipDueToFailure(String instId) {
        Integer failures = bookFailures.get(instId);
        if (failures == null || failures < 3) {
            return false;
        }
        // 连败 3 次后每 4 轮再试一次：既不让卡住的币反复吃预算，也不把它永久踢出采样。
        return failures % BOOK_FAILURE_MAX_SKIP != 0;
    }
    private Double ctv(String instId) {
        InstrumentRow row = instrumentRepository.findById(instId);
        return row == null ? null : decimalOrNull(row.ctVal());
    }

    /** 盘口点差样本的滚动窗口：只保留最近 24 小时，并封顶 {@link #BOOK_SAMPLE_CAP} 个。 */
    static final class BookSamples {
        private final List<Double> spreads = new ArrayList<>();
        private final List<long[]> stamps = new ArrayList<>();
        private Double lastDepthUsd;
        private Double lastSpreadBps;
        private Double lastNotionalUsd;

        synchronized void add(long tsMs, double spreadBps, Double depthUsd) {
            long cutoff = tsMs - 24L * 3600_000L;
            while (!stamps.isEmpty() && stamps.get(0)[0] < cutoff) {
                stamps.remove(0);
                spreads.remove(0);
            }
            while (stamps.size() >= BOOK_SAMPLE_CAP) {
                stamps.remove(0);
                spreads.remove(0);
            }
            stamps.add(new long[] { tsMs });
            spreads.add(spreadBps);
            if (depthUsd != null && depthUsd > 0) {
                lastDepthUsd = depthUsd;
            }
            lastSpreadBps = spreadBps;
        }

        synchronized List<Double> spreadsBps() {
            return new ArrayList<>(spreads);
        }

        synchronized Double lastDepthUsd() {
            return lastDepthUsd;
        }

        synchronized Double lastSpreadBps() {
            return lastSpreadBps;
        }

        /** 最近一次采样的时刻；没有采样返回 null。 */
        synchronized Long lastTsMs() {
            return stamps.isEmpty() ? null : stamps.get(stamps.size() - 1)[0];
        }

        synchronized Double lastNotionalUsd() {
            return lastNotionalUsd;
        }

        synchronized void setLastNotionalUsd(Double value) {
            this.lastNotionalUsd = value;
        }

        synchronized int size() {
            return spreads.size();
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 需要画像的币：当前有持仓的 + 有活跃机器人的 + 已落库需要续期的。
     *
     * <p>刻意不取全市场：画像要 860 根 1H + 1440 根 1m + 90 天资金费 + 盘口，
     * 300 个 SWAP 全跑一遍会把限流吃满。没持仓的币不需要健康度。</p>
     */
    List<String> candidateInstIds() {
        Set<String> out = new LinkedHashSet<>();
        for (HealthTargetSource source : targetSources) {
            try {
                List<String> ids = source.healthTargetInstIds();
                if (ids != null) {
                    out.addAll(ids);
                }
            } catch (RuntimeException ex) {
                // 单个来源失败不能拖垮整轮：其它来源的币照样要出画像。
                log.warn("health target source {} failed: {}", source.getClass().getSimpleName(), ex.toString());
            }
        }
        out.remove(null);
        out.remove("");
        return new ArrayList<>(out);
    }

    private boolean throttled(String instId, long nowMs) {
        Long last = lastProfileAt.get(instId);
        return last != null && nowMs - last < REFRESH_INTERVAL_MS;
    }

    static Double decimalOrNull(BigDecimal value) {
        return value == null ? null : value.doubleValue();
    }

    static Double finiteOrNull(double value) {
        return Double.isFinite(value) ? value : null;
    }

    private static double[] closes(List<KlineRow> rows) {
        return doubles(rows, KlineRow::close);
    }

    private static double[] doubles(List<KlineRow> rows, java.util.function.Function<KlineRow, Double> getter) {
        if (rows == null || rows.isEmpty()) {
            return new double[0];
        }
        double[] out = new double[rows.size()];
        int k = 0;
        for (KlineRow row : rows) {
            Double v = getter.apply(row);
            if (v != null && Double.isFinite(v)) {
                out[k++] = v;
            }
        }
        return k == out.length ? out : java.util.Arrays.copyOf(out, k);
    }
}
