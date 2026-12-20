package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 单个合约（按币）的体检规则。全部是纯函数。
 *
 * <p>真实持仓与影子持仓共用同一套规则：行情新鲜度看标记价自己的时间戳；
 * 止损保护未核实时报 UNKNOWN，不再把「没查到」当成「裸仓」；
 * 缺少计划持有时间或开仓时间时也不再默认「未超时」。</p>
 */
public final class CoinHealthRules {

    public static final double P_CRITICAL = 0.05d;
    public static final double P_WATCH = 0.02d;
    public static final double P_STOP_WARN = 0.30d;
    public static final double MARGIN_EROSION_WARN = 2d;
    public static final double MARGIN_EROSION_CRITICAL = 3d;
    public static final double FUNDING_ANNUAL_WARN = 0.30d;
    /** 持仓期内累计净支出的资金费达到保证金的该比例即提示（WATCH）。 */
    public static final double FUNDING_CUMULATIVE_MARGIN_WARN = 0.01d;
    public static final long FUNDING_SETTLE_WINDOW_MS = 30L * 60_000L;
    public static final double STALE_MULTIPLE = 3d;
    public static final long STALE_ABSOLUTE_MS = 15L * 60_000L;
    /** 盘口深度相对正常水平低于该比例视为流动性恶化。 */
    public static final double DEPTH_RATIO_WARN = 0.5d;
    /** 退出冲击成本超过该基点视为流动性恶化。 */
    public static final double EXIT_IMPACT_WARN_BPS = 50d;

    private CoinHealthRules() {
    }

    public static List<RuleResult> evaluate(CoinContext ctx) {
        List<RuleResult> out = new ArrayList<>();
        out.add(stale(ctx));
        out.add(liquidationProximity(ctx));
        out.add(stopProximity(ctx));
        out.add(marginErosion(ctx));
        out.add(holdTimeout(ctx));
        out.add(fundingBleed(ctx));
        out.add(liquidityDegrade(ctx));
        out.add(noProtection(ctx));
        return out;
    }

    /** 行情陈旧：优先用标记价自身时间戳；没有时才回退到 K 线时间。 */
    static RuleResult stale(CoinContext ctx) {
        String id = HealthRules.POS_PRICE_STALE;
        String kind = HealthObjectKind.COIN;
        long ts = ctx.markTsMs() > 0L ? ctx.markTsMs() : ctx.lastKlineTsMs();
        String source = ctx.markTsMs() > 0L ? "mark" : "kline";
        if (ts <= 0L) {
            return RuleResult.unknown(id, kind, ctx.instId(), "没有标记价或 K 线时间，无法判断行情是否新鲜",
                    RuleResult.map("markTsMs", ctx.markTsMs(), "lastKlineTsMs", ctx.lastKlineTsMs()));
        }
        long age = ctx.nowMs() - ts;
        long typical = ctx.expectedIntervalMs() > 0L ? ctx.expectedIntervalMs() : 60_000L;
        long allowed = Math.min(STALE_ABSOLUTE_MS, Math.max(typical * 3L, (long) (typical * STALE_MULTIPLE)));
        Map<String, Object> metric = RuleResult.map("ageMs", age, "typicalIntervalMs", typical,
                "allowedMs", allowed, "markTsMs", ctx.markTsMs(), "lastKlineTsMs", ctx.lastKlineTsMs(),
                "tsSource", source);
        if (age > allowed) {
            return RuleResult.unknown(id, kind, ctx.instId(),
                    "行情已 " + (age / 1000L) + " 秒未更新（自身典型间隔 " + (typical / 1000L) + " 秒），"
                            + "此刻的距离判断不可信", metric);
        }
        return RuleResult.ok(id, kind, ctx.instId(), "行情新鲜，距上次更新 " + (age / 1000L) + " 秒", metric);
    }

    /** 距强平：概率 + 2×mmr×杠杆硬底线；硬底线是数学事实，不接受数据质量降级。 */
    static RuleResult liquidationProximity(CoinContext ctx) {
        String id = HealthRules.POS_LIQ_PROXIMITY;
        String kind = HealthObjectKind.COIN;
        if (!(ctx.markPx() > 0d) || !(ctx.liqPx() > 0d)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "缺少标记价或强平价，无法计算距强平",
                    RuleResult.map("markPx", ctx.markPx(), "liqPx", ctx.liqPx()));
        }
        double dist = ctx.distToLiqFrac();
        double mmr = ctx.mmr() > 0d ? ctx.mmr() : StressEngine.DEFAULT_MMR;
        double absoluteFloor = 2d * mmr * Math.max(1d, ctx.leverage());
        boolean onAbsoluteFloor = dist < absoluteFloor;
        double sigma = ctx.sigma1hFrac();
        double k = ProbMath.k(dist, sigma, ProbMath.DEFAULT_HORIZON_HOURS);
        double p = ProbMath.twoSidedTail(k);
        Map<String, Object> metric = RuleResult.map("distToLiqPct", dist * 100d, "liqPx", ctx.liqPx(),
                "markPx", ctx.markPx(), "sigma1hPct", sigma * 100d, "k", k, "p", p,
                "absoluteFloorPct", absoluteFloor * 100d, "mmr", mmr, "leverage", ctx.leverage(),
                "profileVersion", ctx.profile() == null ? null : ctx.profile().profileVersion());
        if (onAbsoluteFloor) {
            return new RuleResult(id, kind, ctx.instId(), HealthLevel.CRITICAL, DataQuality.GOOD, true, k, p,
                    "距强平 " + pct(dist) + " 已低于硬底线 " + pct(absoluteFloor) + "（2×mmr×杠杆），任何插针都可能直接触发",
                    metric);
        }
        if (!(sigma > 0d) || Double.isNaN(p)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "该币波动率不可用，无法把距强平折算成概率", metric);
        }
        String level = p >= P_CRITICAL ? HealthLevel.CRITICAL : p >= P_WATCH ? HealthLevel.WATCH : HealthLevel.OK;
        String message = HealthLevel.OK.equals(level)
                ? "距强平 " + pct(dist) + "，约 " + round(k) + " 个标准差，未来 4 小时击穿概率 " + round(p * 100d) + "%"
                : "距强平 " + pct(dist) + " 折合 " + round(k) + " 个标准差，未来 4 小时击穿概率 " + round(p * 100d) + "%";
        return RuleResult.of(id, kind, ctx.instId(), level, ctx.dataQuality(), k, p, message, metric);
    }

    /** 距止损：无止损不适用；保护未核实报 UNKNOWN；止损晚于强平是 CRITICAL。 */
    static RuleResult stopProximity(CoinContext ctx) {
        String id = HealthRules.POS_STOP_PROXIMITY;
        String kind = HealthObjectKind.COIN;
        if (!ctx.hasStop() || !(ctx.stopPx() > 0d)) {
            if (!ctx.protectionKnown()) {
                return RuleResult.unknown(id, kind, ctx.instId(), "尚未核实该仓的止损保护单，无法判断距止损",
                        RuleResult.map("protectionKnown", false, "hasStop", ctx.hasStop()));
            }
            return RuleResult.ok(id, kind, ctx.instId(), "该持仓没有止损价，距止损规则不适用",
                    RuleResult.map("applicable", false, "hasStop", false, "stopPx", ctx.stopPx()));
        }
        boolean stopBehindLiq = ctx.liqPx() > 0d
                && ((ctx.longSide() && ctx.stopPx() <= ctx.liqPx())
                        || (!ctx.longSide() && ctx.stopPx() >= ctx.liqPx()));
        double dist = ctx.distToStopFrac();
        double sigma = ctx.sigma1hFrac();
        double k = ProbMath.k(dist, sigma, ProbMath.DEFAULT_HORIZON_HOURS);
        double p = ProbMath.twoSidedTail(k);
        Map<String, Object> metric = RuleResult.map("distToStopPct", dist * 100d, "stopPx", ctx.stopPx(),
                "markPx", ctx.markPx(), "liqPx", ctx.liqPx(), "sigma1hPct", sigma * 100d, "k", k, "p", p);
        if (stopBehindLiq) {
            return new RuleResult(id, kind, ctx.instId(), HealthLevel.CRITICAL, DataQuality.GOOD, false, k, p,
                    "止损价 " + round(ctx.stopPx()) + " 位于强平价 " + round(ctx.liqPx()) + " 之外，强平会先于止损触发",
                    metric);
        }
        if (Double.isNaN(p)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "该币波动率不可用，无法计算距止损的击穿概率", metric);
        }
        String level = p >= P_STOP_WARN ? HealthLevel.WARN : HealthLevel.OK;
        return RuleResult.of(id, kind, ctx.instId(), level, ctx.dataQuality(), k, p,
                "距止损 " + pct(dist) + "，未来 4 小时触及概率 " + round(p * 100d) + "%", metric);
    }

    /** 浮亏相对波动：unrealizedPnlPct 是百分数，预期波动也换算成百分数。 */
    static RuleResult marginErosion(CoinContext ctx) {
        String id = HealthRules.POS_MARGIN_EROSION;
        String kind = HealthObjectKind.COIN;
        double sigma = ctx.sigma1hFrac();
        double held = Math.max(1d, ctx.heldHours());
        double loss = Math.abs(Math.min(0d, ctx.unrealizedPnlPct()));
        if (!(sigma > 0d)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "该币波动率不可用，无法衡量浮亏相对幅度",
                    RuleResult.map("unrealizedPnlPct", ctx.unrealizedPnlPct()));
        }
        double expectedMovePct = sigma * 100d * Math.sqrt(held);
        double n = loss / expectedMovePct;
        Map<String, Object> metric = RuleResult.map("unrealizedPnlPct", ctx.unrealizedPnlPct(),
                "sigma1hPct", sigma * 100d, "heldHours", held, "expectedMovePct", expectedMovePct, "n", n);
        if (ctx.unrealizedPnlPct() >= 0d) {
            return RuleResult.ok(id, kind, ctx.instId(), "当前为浮盈，不适用浮亏侵蚀判断", metric);
        }
        String level = n >= MARGIN_EROSION_CRITICAL ? HealthLevel.WARN : n >= MARGIN_EROSION_WARN
                ? HealthLevel.WATCH : HealthLevel.OK;
        return RuleResult.of(id, kind, ctx.instId(), level, ctx.dataQuality(), n, Double.NaN,
                "浮亏 " + pct(loss) + " 相当于持仓 " + round(held) + " 小时内正常波动的 " + round(n) + " 倍", metric);
    }

    /** 持仓超时且无趋势：缺少计划持有时间或开仓时间时报 UNKNOWN，不默认 OK。 */
    static RuleResult holdTimeout(CoinContext ctx) {
        String id = HealthRules.POS_HOLD_TIMEOUT;
        String kind = HealthObjectKind.COIN;
        double held = ctx.heldHours();
        double er = ctx.er30m();
        Map<String, Object> metric = RuleResult.map("heldHours", held, "maxHoldHours", ctx.maxHoldHours(),
                "openedAtMs", ctx.openedAtMs(), "er30m", er);
        if (!(ctx.maxHoldHours() > 0d) || ctx.openedAtMs() <= 0L) {
            return RuleResult.unknown(id, kind, ctx.instId(), "缺少开仓时间或计划持有时间，无法判断是否超时", metric);
        }
        if (held < ctx.maxHoldHours()) {
            return RuleResult.ok(id, kind, ctx.instId(), "持仓 " + round(held) + " 小时，未超时", metric);
        }
        if (!Double.isFinite(er)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "已超时但缺少效率比数据，无法判断是否仍有趋势", metric);
        }
        boolean flat = er < 0.2d;
        if (!flat) {
            return RuleResult.ok(id, kind, ctx.instId(), "已超时但仍有趋势（效率比 " + round(er) + "），继续持有合理", metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                "持仓 " + round(held) + " 小时已超计划 " + round(ctx.maxHoldHours()) + " 小时，且效率比仅 "
                        + round(er) + "（价格原地打转）", metric);
    }

    /** 资金费持续不利。 */
    static RuleResult fundingBleed(CoinContext ctx) {
        String id = HealthRules.POS_FUNDING_BLEED;
        String kind = HealthObjectKind.COIN;
        Double rate = ctx.fundingRate();
        if (rate == null) {
            return RuleResult.unknown(id, kind, ctx.instId(), "没有该币的资金费率记录", Map.of());
        }
        double headwind = ctx.longSide() ? rate : -rate;
        double annual = headwind * 3d * 365d;
        Double pctl = ctx.profile() == null ? null : ctx.profile().fundingPctl50();
        boolean extreme = ctx.profile() == null || ctx.profile().fundingPctl95() == null
                || headwind >= ctx.profile().fundingPctl95();
        long untilSettle = ctx.nextFundingTimeMs() == null ? Long.MAX_VALUE
                : ctx.nextFundingTimeMs() - ctx.nowMs();
        Map<String, Object> metric = RuleResult.map("fundingRate", rate, "headwindPer8h", headwind,
                "annualizedPct", annual * 100d, "fundingPctl50", pctl,
                "fundingPctl95", ctx.profile() == null ? null : ctx.profile().fundingPctl95(),
                "untilSettleMs", untilSettle,
                "fundingHistoryKnown", ctx.fundingHistoryKnown(),
                "fundingCumulativeHeadwindPct", ctx.fundingCumulativeHeadwind() == null ? null
                        : ctx.fundingCumulativeHeadwind() * 100d,
                "fundingCumulativeMarginPct", ctx.fundingCumulativeHeadwind() == null || !(ctx.marginUsd() > 0d)
                        ? null : ctx.fundingCumulativeHeadwind() * ctx.notionalUsd() / ctx.marginUsd() * 100d);
        boolean bleeding = annual > FUNDING_ANNUAL_WARN && extreme && untilSettle < FUNDING_SETTLE_WINDOW_MS
                && untilSettle > 0L;
        Double cumulative = ctx.fundingCumulativeHeadwind();
        double cumulativeMargin = cumulative != null && ctx.marginUsd() > 0d
                ? cumulative * ctx.notionalUsd() / ctx.marginUsd() : 0d;
        boolean cumulativeBleed = ctx.fundingHistoryKnown() && cumulative != null && cumulative > 0d
                && cumulativeMargin >= FUNDING_CUMULATIVE_MARGIN_WARN;
        if (!bleeding && !cumulativeBleed) {
            return RuleResult.ok(id, kind, ctx.instId(), "资金费折年化 " + round(annual * 100d) + "%，不构成显著拖累", metric);
        }
        if (!bleeding) {
            return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                    "持仓期内累计净支出资金费 " + round(cumulative * 100d) + "% 名义额（约 "
                            + round(cumulativeMargin * 100d) + "% 保证金），持续侵蚀持仓收益", metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                "持仓方向每 8 小时被抽 " + round(headwind * 100d) + "%（折年化 " + round(annual * 100d)
                        + "%），且将在 " + (untilSettle / 60_000L) + " 分钟后结算", metric);
    }

    /** 盘口恶化：点差极值、深度不足或退出冲击过高；命中时禁止自动平仓。 */
    static RuleResult liquidityDegrade(CoinContext ctx) {
        String id = HealthRules.POS_LIQUIDITY_DEGRADE;
        String kind = HealthObjectKind.COIN;
        Double now = ctx.spreadNowBps();
        if (now == null || ctx.profile() == null || ctx.profile().spreadBpsMed() == null) {
            return RuleResult.unknown(id, kind, ctx.instId(), "缺少盘口或历史点差样本，无法判断流动性是否恶化",
                    RuleResult.map("spreadNowBps", now));
        }
        double med = ctx.profile().spreadBpsMed();
        Double p99 = ctx.profile().spreadBpsP99();
        Double depthRatio = ctx.profile().depthRatio();
        Double exitImpactBps = ctx.profile().exitImpactBps();
        Map<String, Object> metric = RuleResult.map("spreadNowBps", now, "spreadMedBps", med, "spreadP99Bps", p99,
                "depthRatio", depthRatio, "exitImpactBps", exitImpactBps);
        boolean widenedVsMedian = med > 0d && now > 2d * med;
        boolean aboveP99 = p99 != null && p99 > 0d && now > p99;
        boolean thinDepth = depthRatio != null && depthRatio > 0d && depthRatio < DEPTH_RATIO_WARN;
        boolean highImpact = exitImpactBps != null && exitImpactBps > EXIT_IMPACT_WARN_BPS;
        if (!(widenedVsMedian && aboveP99) && !thinDepth && !highImpact) {
            return RuleResult.ok(id, kind, ctx.instId(), "点差 " + round(now) + " bps，处于正常区间（中位 "
                    + round(med) + " bps）", metric);
        }
        String reason = thinDepth || highImpact
                ? "深度比 " + round(depthRatio == null ? 0d : depthRatio) + "、退出冲击 "
                        + round(exitImpactBps == null ? 0d : exitImpactBps) + " bps"
                : "点差扩到 " + round(now) + " bps（中位 " + round(med) + " bps，历史 p99 "
                        + round(p99 == null ? 0d : p99) + " bps）";
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                reason + "，本轮禁止自动平仓以免滑点超过止损", metric);
    }

    /** 没有止损的裸仓：未核实报 UNKNOWN；确认无保护 WATCH，临近强平 WARN。 */
    public static RuleResult noProtection(CoinContext ctx) {
        String id = HealthRules.POS_NO_PROTECTION;
        String kind = HealthObjectKind.COIN;
        Map<String, Object> metric = RuleResult.map("hasStop", ctx.hasStop(), "stopPx", ctx.stopPx(),
                "protectionKnown", ctx.protectionKnown(), "leverage", ctx.leverage(),
                "distToLiqPct", ctx.distToLiqFrac() * 100d);
        if (ctx.hasStop()) {
            return RuleResult.ok(id, kind, ctx.instId(), "有止损价 " + round(ctx.stopPx()) + "，风险边界明确", metric);
        }
        if (!ctx.protectionKnown()) {
            return RuleResult.unknown(id, kind, ctx.instId(), "尚未核实该仓是否挂有止损保护单", metric);
        }
        if (!(ctx.markPx() > 0d)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "拿不到标记价，无法描述该仓的退出路径", metric);
        }
        double dist = ctx.distToLiqFrac();
        double mmr = ctx.mmr() > 0d ? ctx.mmr() : StressEngine.DEFAULT_MMR;
        double floor = 2d * mmr * Math.max(1d, ctx.leverage());
        double sigma = ctx.sigma1hFrac();
        double p = sigma > 0d ? ProbMath.twoSidedTail(ProbMath.k(dist, sigma, ProbMath.DEFAULT_HORIZON_HOURS)) : Double.NaN;
        boolean nearLiq = Double.isFinite(dist) && (dist < floor || (!Double.isNaN(p) && p >= P_WATCH));
        String level = nearLiq ? HealthLevel.WARN : HealthLevel.WATCH;
        return RuleResult.of(id, kind, ctx.instId(), level, ctx.dataQuality(), Double.NaN, p,
                "该仓没有止损价，距强平 " + round(dist * 100d) + "%（" + round(ctx.leverage())
                        + " 倍杠杆）是唯一的风险边界" + (nearLiq ? "，且已临近强平" : ""), metric);
    }

    private static String pct(double frac) {
        return round(frac * 100d) + "%";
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
