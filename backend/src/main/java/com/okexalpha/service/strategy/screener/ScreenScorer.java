package com.okexalpha.service.strategy.screener;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.strategy.health.CoinProfileMath;

/**
 * 筛选打分器：硬过滤 + 五因子分位加权打分。
 *
 * <p>纯函数，零 IO、零配置读取：阈值、权重、"现在几点" 全部由调用方传入，
 * 所以可以对跨轮漂移、时区、空池这些事写确定性断言。</p>
 *
 * <p>设计上有两个刻意的选择：</p>
 * <ul>
 *   <li><b>权重带符号。</b>点差、冲击、反弹是负向因子，权重本身就是负数。
 *       因此打分直接乘原始分位 {@code w * pctl}，而不是先做 {@code 1 - pctl} 再乘正权重——
 *       后者在只有两个候选时会把最好的那个也压掉一半分数，方向会翻。</li>
 *   <li><b>分位池只用通过者。</b>被过滤掉的币往往正是因为数据脏才被丢掉，
 *       把它们算进分位会让好币的分位系统性偏移。</li>
 * </ul>
 */
@Service
public class ScreenScorer {

    /** 一档筛选参数（对应 yml 里 okx.screener 的阈值段）。 */
    public record Params(
            int minListDays,
            double minLever,
            double maxSpreadBps,
            double minDepthRatio,
            double minCoveragePct,
            int maxProfileAgeMinutes) {

        public static Params defaults() {
            return new Params(
                    ScreenerDefaults.DEFAULT_MIN_LIST_DAYS,
                    ScreenerDefaults.DEFAULT_MIN_LEVER,
                    ScreenerDefaults.DEFAULT_MAX_SPREAD_BPS,
                    ScreenerDefaults.DEFAULT_MIN_DEPTH_RATIO,
                    ScreenerDefaults.DEFAULT_MIN_COVERAGE_PCT,
                    ScreenerDefaults.DEFAULT_MAX_PROFILE_AGE_MINUTES);
        }
    }

    /** 五因子权重。负号即代表"越小越好"，不要在这里取反。 */
    public record Weights(double turnover, double spread, double exitImpact, double sigma, double bounce) {

        public static Weights defaults() {
            return new Weights(
                    ScreenerDefaults.DEFAULT_W_TURNOVER,
                    ScreenerDefaults.DEFAULT_W_SPREAD,
                    ScreenerDefaults.DEFAULT_W_EXIT_IMPACT,
                    ScreenerDefaults.DEFAULT_W_SIGMA,
                    ScreenerDefaults.DEFAULT_W_BOUNCE);
        }

        public double sum() {
            return turnover + spread + exitImpact + sigma + bounce;
        }
    }

    /**
     * 一个待筛标的。
     *
     * @param coveragePct 1H K 线覆盖率百分比（0~100），缺失表示没数据
     */
    public record Candidate(
            String instId,
            Long listTimeMs,
            double maxLever,
            boolean tradable,
            CoinProfile profile,
            Double coveragePct) {
    }

    /**
     * 打分结果。
     *
     * <p>落选者 {@code score} 与 {@code rank} 恒为 null：被过滤的标的不能占名次，
     * 否则前端表格里会出现"第 3 名但没通过"这种自相矛盾的行。</p>
     */
    public record Scored(
            String instId,
            boolean passed,
            String rejectCode,
            Double score,
            Integer rank,
            Map<String, Object> components) {
    }

    private static final long DAY_MS = 24L * 3600 * 1000;
    private static final long MINUTE_MS = 60_000L;

    /**
     * 打分。
     *
     * @param candidates 待筛池（null 视为空）
     * @param nowMs      当前时刻（毫秒），用于判断上市时长与画像新鲜度
     * @return 按分数倒序的完整列表：通过者在前且 rank 连续，落选者带原因码垫后
     */
    public List<Scored> score(List<Candidate> candidates, Params params, Weights weights, long nowMs) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Params p = params == null ? Params.defaults() : params;
        Weights w = weights == null ? Weights.defaults() : weights;

        List<Candidate> passers = new ArrayList<>();
        List<Scored> rejected = new ArrayList<>();
        for (Candidate c : candidates) {
            if (c == null || c.instId() == null) {
                continue;
            }
            String code = rejectCode(c, p, nowMs);
            if (code == null) {
                passers.add(c);
            } else {
                rejected.add(new Scored(c.instId(), false, code, null, null, Map.of()));
            }
        }

        List<Scored> scored = new ArrayList<>(passers.size());
        if (!passers.isEmpty()) {
            // 分位池：每个因子一份通过者们的值列表（null 不进池）
            List<Double> turnoverPool = pool(passers, c -> c.profile().turnoverUsd24h());
            List<Double> spreadPool = pool(passers, c -> c.profile().spreadBpsMed());
            List<Double> impactPool = pool(passers, c -> c.profile().exitImpactBps());
            List<Double> sigmaPool = pool(passers, c -> c.profile().sigma1hPct());
            List<Double> bouncePool = pool(passers, c -> c.profile().maxAdverseBounce30d());

            List<Raw> raws = new ArrayList<>(passers.size());
            for (Candidate c : passers) {
                CoinProfile pr = c.profile();
                Map<String, Object> components = new LinkedHashMap<>();
                double raw = 0d;
                raw += factor(components, "turnover", pr.turnoverUsd24h(), turnoverPool, w.turnover());
                raw += factor(components, "spread", pr.spreadBpsMed(), spreadPool, w.spread());
                raw += factor(components, "exitImpact", pr.exitImpactBps(), impactPool, w.exitImpact());
                raw += factor(components, "sigma", pr.sigma1hPct(), sigmaPool, w.sigma());
                raw += factor(components, "bounce", pr.maxAdverseBounce30d(), bouncePool, w.bounce());
                components.put("rawScore", raw);
                raws.add(new Raw(c.instId(), raw, components));
            }

            double min = raws.stream().mapToDouble(Raw::raw).min().orElse(0d);
            double max = raws.stream().mapToDouble(Raw::raw).max().orElse(0d);
            boolean flat = !(max > min);

            for (Raw r : raws) {
                // 分数归一化到 0~100：权重带符号，raw 的上下界随池子漂移，
                // 直接乘 100 会让不同轮次的分数不可比。全池同分时给 0。
                double normalized = flat ? 0d : (r.raw() - min) / (max - min) * 100d;
                r.components().put("normalizedScore", normalized);
                scored.add(new Scored(r.instId(), true, null, normalized, null,
                        Map.copyOf(r.components())));
            }
            scored.sort(Comparator.comparing(Scored::score).reversed());
        }

        // rank 只在通过者内部连续编号
        List<Scored> ranked = new ArrayList<>(scored.size());
        for (int i = 0; i < scored.size(); i++) {
            Scored s = scored.get(i);
            ranked.add(new Scored(s.instId(), true, null, s.score(), i + 1, s.components()));
        }
        ranked.addAll(rejected);
        return ranked;
    }

    // ------------------------------------------------------------------ 硬过滤

    /**
     * 按固定顺序判断，命中即返回原因码；全部通过返回 null。
     *
     * <p>顺序不是随意的：先排除"根本不是这个市场"的，再排除"不能下单"的，
     * 最后才轮到"数据不够好"。这样同一个币只拿一个最本质的原因码。</p>
     */
    private String rejectCode(Candidate c, Params p, long nowMs) {
        if (!c.instId().endsWith("-USDT-SWAP")) {
            return ScreenerDefaults.REJECT_NOT_USDT_SWAP;
        }
        if (!c.tradable()) {
            return ScreenerDefaults.REJECT_NOT_TRADABLE;
        }
        if (c.listTimeMs() == null || nowMs - c.listTimeMs() < (long) p.minListDays() * DAY_MS) {
            return ScreenerDefaults.REJECT_TOO_YOUNG;
        }
        if (c.maxLever() < p.minLever()) {
            return ScreenerDefaults.REJECT_LEVER_TOO_LOW;
        }
        CoinProfile pr = c.profile();
        if (pr == null) {
            return ScreenerDefaults.REJECT_NO_PROFILE;
        }
        if (pr.computedAt() == null
                || nowMs - pr.computedAt().toInstant().toEpochMilli() > (long) p.maxProfileAgeMinutes() * MINUTE_MS) {
            return ScreenerDefaults.REJECT_PROFILE_STALE;
        }
        if (pr.insufficient()) {
            return ScreenerDefaults.REJECT_PROFILE_INSUFFICIENT;
        }
        if (c.coveragePct() == null || c.coveragePct() < p.minCoveragePct()) {
            return ScreenerDefaults.REJECT_DATA_INSUFFICIENT;
        }
        if (!CoinProfile.TIER_A.equals(pr.liqTier()) && !CoinProfile.TIER_B.equals(pr.liqTier())) {
            return ScreenerDefaults.REJECT_TOO_ILLIQUID;
        }
        if (pr.spreadBpsMed() != null && pr.spreadBpsMed() > p.maxSpreadBps()) {
            return ScreenerDefaults.REJECT_SPREAD_TOO_WIDE;
        }
        if (pr.depthRatio() != null && pr.depthRatio() < p.minDepthRatio()) {
            return ScreenerDefaults.REJECT_BOOK_TOO_THIN;
        }
        return null;
    }

    // ------------------------------------------------------------------ 打分

    /** 单个因子的分位与贡献，写进 components 供复盘。返回该因子的加权贡献。 */
    private static double factor(Map<String, Object> components, String key, Double value,
            List<Double> pool, double weight) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("raw", value);
        Double pctl = CoinProfileMath.rank(pool, value);
        if (value == null || pctl == null) {
            // 缺数据不是"跳过权重"：记 0 贡献并显式标记，
            // 否则重归一化会把"没数据"洗成"好成绩"。
            m.put("pctl", null);
            m.put("contribution", 0d);
            m.put("null", true);
            components.put(key, m);
            return 0d;
        }
        double contribution = weight * pctl;
        m.put("pctl", pctl);
        m.put("weight", weight);
        m.put("contribution", contribution);
        components.put(key, m);
        return contribution;
    }

    private static List<Double> pool(List<Candidate> passers,
            java.util.function.Function<Candidate, Double> getter) {
        List<Double> out = new ArrayList<>(passers.size());
        for (Candidate c : passers) {
            Double v = getter.apply(c);
            if (v != null && Double.isFinite(v)) {
                out.add(v);
            }
        }
        return out;
    }

    private record Raw(String instId, double raw, Map<String, Object> components) {
    }
}
