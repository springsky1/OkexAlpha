package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组合层规则：跨币的敞口、板块簇集中度、账户回撤。
 *
 * <p>组合层存在的理由很朴素：单币都健康，组合仍可能致命。三个 meme 币各占权益 8%，
 * 单看每个都在 C 层的 2% 上限之内，但它们在同一个消息面里一起腰斩，账户实际承受的是 24%。
 * 这类风险没有任何一条单币规则能看见。</p>
 *
 * <p>口径上有一条容易写错且后果很重的细节：<b>敞口必须按「已成交名义额」算，不能按「计划上限」算</b>。
 * 一台刚建仓一层的机器人，计划上限是它的五倍；按上限算会把正常建仓报成超限，
 * 从而让这条规则在实盘里被迅速无视。上限只在「建仓前的预算校验」里使用。</p>
 */
public final class PortfolioRules {

    /** 单币敞口占权益上限：按流动性分层，A 层 10%、B 层 5%、C 层 2%。 */
    public static final double EXPOSURE_CAP_A = 0.10d;
    public static final double EXPOSURE_CAP_B = 0.05d;
    public static final double EXPOSURE_CAP_C = 0.02d;

    /** 板块簇集中度上限。 */
    public static final double CLUSTER_CAP = 0.25d;

    /** 账户回撤阈值。 */
    public static final double DRAWDOWN_WARN = 0.10d;
    public static final double DRAWDOWN_CRITICAL = 0.15d;

    private PortfolioRules() {
    }

    /** 单币敞口的聚合输入。 */
    public record CoinExposure(String instId, double perpetualNotionalUsd, double botsFilledNotionalUsd,
            String liqTier) {

        public double totalNotionalUsd() {
            return perpetualNotionalUsd + botsFilledNotionalUsd;
        }
    }

    /** 板块簇的聚合输入。 */
    public record ClusterExposure(String cluster, List<String> instIds, double notionalUsd) {
    }

    /** 按分层给单币敞口上限。 */
    public static double exposureCap(String liqTier) {
        if ("A".equals(liqTier)) {
            return EXPOSURE_CAP_A;
        }
        if ("B".equals(liqTier)) {
            return EXPOSURE_CAP_B;
        }
        return EXPOSURE_CAP_C;
    }

    /** 逐币校验敞口。每个币产出一条结果（不聚合，便于按币查看）。 */
    public static List<RuleResult> coinExposure(List<CoinExposure> exposures, double equityUsd,
            Map<String, String> qualityByInst) {
        List<RuleResult> out = new ArrayList<>();
        if (!(equityUsd > 0d)) {
            out.add(RuleResult.unknown(HealthRules.COIN_EXPOSURE, HealthObjectKind.PORTFOLIO, "ALL",
                    "缺少账户权益，无法计算敞口占比", RuleResult.map("equityUsd", equityUsd)));
            return out;
        }
        for (CoinExposure e : exposures) {
            double fraction = e.totalNotionalUsd() / equityUsd;
            double cap = exposureCap(e.liqTier());
            Map<String, Object> metric = RuleResult.map("perpetualNotionalUsd", e.perpetualNotionalUsd(),
                    "botsFilledNotionalUsd", e.botsFilledNotionalUsd(), "totalNotionalUsd", e.totalNotionalUsd(),
                    "equityUsd", equityUsd, "fraction", fraction, "cap", cap, "liqTier", e.liqTier());
            String quality = qualityByInst == null ? DataQuality.GOOD
                    : qualityByInst.getOrDefault(e.instId(), DataQuality.GOOD);
            if (fraction <= cap) {
                out.add(RuleResult.ok(HealthRules.COIN_EXPOSURE, HealthObjectKind.PORTFOLIO, e.instId(),
                        "敞口占权益 " + round(fraction * 100d) + "%，上限 " + round(cap * 100d) + "%", metric));
                continue;
            }
            // 超过上限 1.5 倍才算 WARN；刚越线只给 WATCH，避免在建仓过程中反复闪烁。
            String level = fraction > cap * 1.5d ? HealthLevel.WARN : HealthLevel.WATCH;
            out.add(RuleResult.of(HealthRules.COIN_EXPOSURE, HealthObjectKind.PORTFOLIO, e.instId(), level, quality,
                    Double.NaN, Double.NaN,
                    "敞口占权益 " + round(fraction * 100d) + "% 已超过 " + round(cap * 100d) + "% 上限", metric));
        }
        return out;
    }

    /** 板块簇集中度：同簇币在极端行情里相关性接近 1，必须合并看。 */
    public static List<RuleResult> clusterExposure(List<ClusterExposure> clusters, double equityUsd) {
        List<RuleResult> out = new ArrayList<>();
        if (!(equityUsd > 0d)) {
            out.add(RuleResult.unknown(HealthRules.CLUSTER_EXPOSURE, HealthObjectKind.PORTFOLIO, "ALL",
                    "缺少账户权益，无法计算簇集中度", RuleResult.map("equityUsd", equityUsd)));
            return out;
        }
        for (ClusterExposure c : clusters) {
            double fraction = c.notionalUsd() / equityUsd;
            Map<String, Object> metric = RuleResult.map("cluster", c.cluster(), "instIds", c.instIds(),
                    "notionalUsd", c.notionalUsd(), "equityUsd", equityUsd, "fraction", fraction,
                    "cap", CLUSTER_CAP);
            if (fraction <= CLUSTER_CAP) {
                out.add(RuleResult.ok(HealthRules.CLUSTER_EXPOSURE, HealthObjectKind.PORTFOLIO, c.cluster(),
                        "簇敞口占权益 " + round(fraction * 100d) + "%", metric));
                continue;
            }
            out.add(RuleResult.of(HealthRules.CLUSTER_EXPOSURE, HealthObjectKind.PORTFOLIO, c.cluster(),
                    HealthLevel.WATCH, DataQuality.GOOD, Double.NaN, Double.NaN,
                    "板块 " + c.cluster() + " 合计敞口占权益 " + round(fraction * 100d) + "%，超过 "
                            + round(CLUSTER_CAP * 100d) + "%（" + String.join(",", c.instIds()) + "）", metric));
        }
        return out;
    }

    /**
     * 账户回撤。
     *
     * <p>只做风险提示、不阻断下单：回撤是账户已经发生的结果，不是「现在不能下单」的理由。</p>
     *
     * <p>调用方必须保证 equity 与 peak 来自同一本账（实盘账户权益快照，或影子账本快照），
     * 不能拿实盘权益去比影子峰值。未实现盈亏只作为参考写入 metric，不再因为浮盈为正就把回撤判成 OK
     * （那会让 85% 的回撤随浮盈亏在 0 附近翻正负而一会消失一会出现）。</p>
     */
    public static RuleResult accountDrawdown(double equityUsd, double peakEquityUsd, double unrealizedPnlUsd,
            String basis) {
        String id = HealthRules.ACCOUNT_DRAWDOWN;
        String kind = HealthObjectKind.PORTFOLIO;
        if (!(equityUsd > 0d) || !(peakEquityUsd > 0d)) {
            return RuleResult.unknown(id, kind, "ACCOUNT", "缺少权益或峰值权益，无法计算回撤",
                    RuleResult.map("equityUsd", equityUsd, "peakEquityUsd", peakEquityUsd));
        }
        double drawdown = (peakEquityUsd - equityUsd) / peakEquityUsd;
        Map<String, Object> metric = RuleResult.map("equityUsd", equityUsd, "peakEquityUsd", peakEquityUsd,
                "drawdown", drawdown, "basis", basis == null ? "SHADOW" : basis);
        if (Double.isFinite(unrealizedPnlUsd)) {
            metric.put("unrealizedPnlUsd", unrealizedPnlUsd);
        }
        String label = "REAL".equals(basis) ? "实盘账户权益" : "影子账本权益";
        String level = drawdown >= DRAWDOWN_CRITICAL ? HealthLevel.CRITICAL
                : drawdown >= DRAWDOWN_WARN ? HealthLevel.WARN : HealthLevel.OK;
        return RuleResult.of(id, kind, "ACCOUNT", level, DataQuality.GOOD, Double.NaN, Double.NaN,
                label + "自峰值回撤 " + round(drawdown * 100d) + "%（" + round(peakEquityUsd) + " → "
                        + round(equityUsd) + "）", metric);
    }

    /** 把逐币敞口聚合成板块簇。分簇是静态表，宁可粗也不要用动态相关性——后者在极端行情里会失效。 */
    public static Map<String, String> defaultClusters() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("BTC", "MAJOR");
        out.put("ETH", "MAJOR");
        out.put("SOL", "L1");
        out.put("AVAX", "L1");
        out.put("SUI", "L1");
        out.put("ARB", "L2");
        out.put("OP", "L2");
        out.put("DOGE", "MEME");
        out.put("SHIB", "MEME");
        out.put("PEPE", "MEME");
        out.put("WIF", "MEME");
        out.put("UNI", "DEFI");
        out.put("AAVE", "DEFI");
        out.put("LINK", "DEFI");
        return out;
    }

    /** 从 instId 推出币种（BTC-USDT-SWAP → BTC）。未知币种归入 OTHER，不隐藏。 */
    public static String clusterOf(String instId) {
        if (instId == null || instId.isBlank()) {
            return "OTHER";
        }
        String base = instId.split("-")[0].toUpperCase(java.util.Locale.ROOT);
        return defaultClusters().getOrDefault(base, "OTHER");
    }

    private static String round(double value) {
        if (!Double.isFinite(value)) {
            return "—";
        }
        if (Math.abs(value) >= 100d) {
            return String.valueOf(Math.round(value));
        }
        return String.valueOf(Math.round(value * 100d) / 100d);
    }
}
