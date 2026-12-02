package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 单个合约（按币）的体检规则。
 *
 * <p>全部是纯函数：吃一个 {@link CoinContext}，吐一组 {@link RuleResult}。没有 Spring、没有仓库、没有时钟。
 * 这样同一份历史数据无论重放多少次都得到同一份结论，反事实回放与事后复盘才有意义。</p>
 *
 * <p>阈值的组织方式遵循一条硬规矩：<b>常数只允许出现在两类地方</b>——
 * 数学硬边界（维持保证金率、杠杆倒数）与分位数秩（自身历史的 p95/p99）。
 * 其余一律由本币自己的波动折算而来。所以下面看不到「距强平 15%」这种数字。</p>
 */
public final class CoinHealthRules {

    /** 击穿概率阈值：达到即 CRITICAL（服务端还有持续性确认兜着，不会单轮生效）。 */
    public static final double P_CRITICAL = 0.05d;

    /** 击穿概率阈值：达到即 WATCH（先看着，不动作）。 */
    public static final double P_WATCH = 0.02d;

    /** 止损击穿概率达到即 WARN。止损比强平可以更早被提示，因为它的处置成本低得多。 */
    public static final double P_STOP_WARN = 0.30d;

    /** 浮亏折波动倍数的告警门槛。 */
    public static final double MARGIN_EROSION_WARN = 2d;
    public static final double MARGIN_EROSION_CRITICAL = 3d;

    /** 资金费折年化超过这个比例才算「显著放血」。 */
    public static final double FUNDING_ANNUAL_WARN = 0.30d;

    /** 距下一次结算少于该毫秒数才提示资金费（快结算了才有意义）。 */
    public static final long FUNDING_SETTLE_WINDOW_MS = 30L * 60_000L;

    /** 行情陈旧判据：实际间隔超过「自身典型间隔」的倍数。 */
    public static final double STALE_MULTIPLE = 3d;

    /** 行情陈旧判据的绝对上限：再慢也不许超过这个时长仍算新鲜。 */
    public static final long STALE_ABSOLUTE_MS = 15L * 60_000L;

    private CoinHealthRules() {
    }

    /** 跑完该币的全部规则。始终返回全部规则的结果（含 OK），绝不省略。 */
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

    // ---------------------------------------------------------------- 行情陈旧

    /**
     * 行情陈旧。
     *
     * <p>这一条必须排在最前面，因为它是所有距离判断的前提。判据用「该币自身的历史更新间隔」而不是全局，
     * 冷门币十分钟一根是正常的，热门币十分钟没动就有问题。命中时只能报 UNKNOWN——
     * 拿旧价算出来的距离不是风险，是幻觉。</p>
     */
    static RuleResult stale(CoinContext ctx) {
        String id = HealthRules.POS_PRICE_STALE;
        String kind = HealthObjectKind.COIN;
        if (ctx.lastKlineTsMs() <= 0L) {
            return RuleResult.unknown(id, kind, ctx.instId(), "没有该币的 K 线记录，无法判断行情是否新鲜",
                    RuleResult.map("lastKlineTsMs", ctx.lastKlineTsMs()));
        }
        long age = ctx.nowMs() - ctx.lastKlineTsMs();
        long typical = ctx.expectedIntervalMs() > 0L ? ctx.expectedIntervalMs() : 60_000L;
        long allowed = Math.min(STALE_ABSOLUTE_MS, Math.max(typical * 3L, (long) (typical * STALE_MULTIPLE)));
        Map<String, Object> metric = RuleResult.map("ageMs", age, "typicalIntervalMs", typical,
                "allowedMs", allowed, "lastKlineTsMs", ctx.lastKlineTsMs());
        if (age > allowed) {
            return RuleResult.unknown(id, kind, ctx.instId(),
                    "该币行情已 " + (age / 1000L) + " 秒未更新（自身典型间隔 " + (typical / 1000L) + " 秒），"
                            + "此刻的距离判断不可信", metric);
        }
        return RuleResult.ok(id, kind, ctx.instId(), "行情新鲜，距上次更新 " + (age / 1000L) + " 秒", metric);
    }

    // ---------------------------------------------------------------- 距强平

    /**
     * 距强平。
     *
     * <p>两条判据任一命中即报：
     * ① <b>概率</b>：按本币波动折算，未来 H 小时内触及强平价的概率；
     * ② <b>绝对底线</b>：距离小于「维持保证金率 × 杠杆」的两倍。第二条与波动无关，是纯数学硬边界——
     * 到这个位置，任何一点插针都可能直接触发，不该再等波动率算完。</p>
     */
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
            // 绝对底线不参与概率折算，也不接受数据质量降级——它就是数学事实。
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

    // ---------------------------------------------------------------- 距止损

    /** 距止损：用与强平同一套概率折算，只是阈值更宽松（止损是主动边界，被碰到是正常交易的一部分）。 */
    static RuleResult stopProximity(CoinContext ctx) {
        String id = HealthRules.POS_STOP_PROXIMITY;
        String kind = HealthObjectKind.COIN;
        if (!ctx.hasStop() || !(ctx.stopPx() > 0d)) {
            return RuleResult.ok(id, kind, ctx.instId(), "该持仓没有止损价（机器人策略以强平为唯一出口）",
                    RuleResult.map("stopPx", ctx.stopPx()));
        }
        double dist = ctx.distToStopFrac();
        double sigma = ctx.sigma1hFrac();
        double k = ProbMath.k(dist, sigma, ProbMath.DEFAULT_HORIZON_HOURS);
        double p = ProbMath.twoSidedTail(k);
        Map<String, Object> metric = RuleResult.map("distToStopPct", dist * 100d, "stopPx", ctx.stopPx(),
                "markPx", ctx.markPx(), "sigma1hPct", sigma * 100d, "k", k, "p", p);
        if (Double.isNaN(p)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "该币波动率不可用，无法计算距止损的击穿概率", metric);
        }
        String level = p >= P_STOP_WARN ? HealthLevel.WARN : HealthLevel.OK;
        return RuleResult.of(id, kind, ctx.instId(), level, ctx.dataQuality(), k, p,
                "距止损 " + pct(dist) + "，未来 4 小时触及概率 " + round(p * 100d) + "%", metric);
    }

    // ---------------------------------------------------------------- 浮亏侵蚀

    /**
     * 浮亏相对波动。
     *
     * <p>核心是「这笔亏损相对于这个币在持仓期间能走出的正常波动有多大」。
     * 同一个 −8%，对一个两小时里 σ 就有 3% 的小币只是噪声，对一个 σ 只有 0.4% 的大币已经是异常。</p>
     */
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
        // 单位必须对齐：unrealizedPnlPct 是百分数（-8 表示 −8%），所以正常波动也换成百分数再相除。
        // 早先误用 sigma 的小数形式（0.004）当分母，导致每笔浮亏都被算成上千个标准差。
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

    // ---------------------------------------------------------------- 超时持仓

    /**
     * 无止损裸仓。
     *
     * <p>为什么单独成一条而不是塞进「距止损」：距止损规则的前提是止损价存在，止损不存在时它只能沉默，
     * 沉默在页面上等于安全。这条规则把「看不见边界」本身报出来——它是可操作的信息（去挂一个止损，
     * 或者承认自己在赌方向），而不是一个可以被概率稀释的风险。</p>
     *
     * <p>级别封顶 WATCH：看不到止损不等于一定危险，很多网格/马丁仓位本来就是以强平为出口。
     * 需要真报警时它会被 {@link HealthArbiter} 按持续性确认升级，而不是一上线就刷屏。</p>
     */
    public static RuleResult noProtection(CoinContext ctx) {
        String id = HealthRules.POS_NO_PROTECTION;
        String kind = HealthObjectKind.COIN;
        Map<String, Object> metric = RuleResult.map("hasStop", ctx.hasStop(), "stopPx", ctx.stopPx(),
                "leverage", ctx.leverage(), "distToLiqPct", ctx.distToLiqFrac() * 100d);
        if (ctx.hasStop()) {
            return RuleResult.ok(id, kind, ctx.instId(), "有止损价 " + round(ctx.stopPx()) + "，风险边界明确",
                    metric);
        }
        if (!(ctx.markPx() > 0d)) {
            return RuleResult.unknown(id, kind, ctx.instId(), "拿不到标记价，无法描述该仓的退出路径", metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                "该仓没有止损价，距强平 " + round(ctx.distToLiqFrac() * 100d) + "%（" + round(ctx.leverage())
                        + " 倍杠杆）是唯一的风险边界", metric);
    }

    /**
     * 持仓超时且无趋势。
     *
     * <p>只有「超时」还不够——趋势单持有久一点是正常的。
     * 加上效率比条件，判断的是「时间过去了但价格没有走出方向」，那是资金被无效占用。</p>
     */
    static RuleResult holdTimeout(CoinContext ctx) {
        String id = HealthRules.POS_HOLD_TIMEOUT;
        String kind = HealthObjectKind.COIN;
        double held = ctx.heldHours();
        double er = ctx.er30m();
        Map<String, Object> metric = RuleResult.map("heldHours", held, "maxHoldHours", ctx.maxHoldHours(),
                "er30m", er);
        if (!(ctx.maxHoldHours() > 0d) || held < ctx.maxHoldHours()) {
            return RuleResult.ok(id, kind, ctx.instId(), "持仓 " + round(held) + " 小时，未超时", metric);
        }
        boolean flat = Double.isFinite(er) && er < 0.2d;
        if (!flat) {
            return RuleResult.ok(id, kind, ctx.instId(), "已超时但仍有趋势（效率比 " + round(er) + "），继续持有合理",
                    metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                "持仓 " + round(held) + " 小时已超计划 " + round(ctx.maxHoldHours()) + " 小时，且效率比仅 "
                        + round(er) + "（价格原地打转）", metric);
    }

    // ---------------------------------------------------------------- 资金费

    /**
     * 资金费持续不利。
     *
     * <p>三重条件同时满足才提示：费率折算年化够高、处于该币自身的历史高位、且即将结算。
     * 只看绝对费率会误报——很多小币的费率长期就在 0.01% 以上，那是常态而不是风险。</p>
     */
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
                "untilSettleMs", untilSettle);
        boolean bleeding = annual > FUNDING_ANNUAL_WARN && extreme && untilSettle < FUNDING_SETTLE_WINDOW_MS
                && untilSettle > 0L;
        if (!bleeding) {
            return RuleResult.ok(id, kind, ctx.instId(), "资金费折年化 " + round(annual * 100d) + "%，不构成显著拖累",
                    metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN, Double.NaN,
                "持仓方向每 8 小时被抽 " + round(headwind * 100d) + "%（折年化 " + round(annual * 100d)
                        + "%），且将在 " + (untilSettle / 60_000L) + " 分钟后结算", metric);
    }

    // ---------------------------------------------------------------- 流动性

    /**
     * 盘口恶化。
     *
     * <p>这条规则的处置方向与其它规则相反：它命中时不是催你平仓，而是<b>禁止</b>本轮自动平仓。
     * 薄盘里市价止损的滑点可能比止损本身亏得更多，那才是真正的损失来源。</p>
     */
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
        Map<String, Object> metric = RuleResult.map("spreadNowBps", now, "spreadMedBps", med, "spreadP99Bps", p99,
                "depthRatio", ctx.profile().depthRatio(), "exitImpactBps", ctx.profile().exitImpactBps());
        boolean widenedVsMedian = med > 0d && now > 2d * med;
        boolean aboveP99 = p99 != null && p99 > 0d && now > p99;
        if (!(widenedVsMedian && aboveP99)) {
            return RuleResult.ok(id, kind, ctx.instId(), "点差 " + round(now) + " bps，处于正常区间（中位 "
                    + round(med) + " bps）", metric);
        }
        return RuleResult.of(id, kind, ctx.instId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "点差扩到 " + round(now) + " bps（中位 " + round(med) + " bps，历史 p99 " + round(p99 == null ? 0d : p99)
                        + " bps），本轮禁止自动平仓以免滑点超过止损", metric);
    }

    // ---------------------------------------------------------------- 小工具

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
