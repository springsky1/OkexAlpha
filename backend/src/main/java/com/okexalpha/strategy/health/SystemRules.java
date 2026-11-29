package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 系统层规则：这些不是某个币或某台机器人的问题，而是「整套系统还看不看得见市场」。
 *
 * <p>它们与业务规则的关键差别在于<b>作用范围</b>：一条 POS_LIQ_PROXIMITY 只说明某个币危险，
 * 一条 API_ERROR_RATE 说明的是「现在所有判断都可能建立在旧数据上」。所以系统层规则的产出
 * 会作为全局质量输入，压低同批其它规则的可信度——这也是为什么它们大多不参与阻断，
 * 只负责把「看不清」这件事说出来。</p>
 *
 * <p>这里做了一处刻意的拆解：API 错误率按端点组分开看。行情类接口失败只是「数据旧了」，
 * 顶多降级到 WATCH；交易类接口失败才是「该动手时动不了」，才允许阻断。
 * 把两类混成一个数，结果是行情抖动时连正常下单都被挡。</p>
 */
public final class SystemRules {

    /** 行情的滞后倍数上限：超过该倍数说明该币的 K 线已经跟不上。 */
    public static final double MARKET_LAG_MULTIPLE = 3d;

    /** 行情接口失败率超过该值只降级可信度（不阻断）。 */
    public static final double API_MARKET_FAIL_WARN = 0.50d;

    /** 交易接口失败率超过该值才允许阻断新开仓。 */
    public static final double API_TRADE_FAIL_BLOCK = 0.20d;

    /** 体检自身停摆的倍数上限。 */
    public static final double SCHEDULER_LAG_MULTIPLE = 3d;

    private SystemRules() {
    }

    /** 系统层的输入快照。所有字段都由上层查好传入，本层不做 IO。 */
    public record SystemContext(double worstMarketLagRatio, long apiMarketTotal, long apiMarketFail,
            long apiTradeTotal, long apiTradeFail, long runningBackfills, long schedulerLagMs,
            long schedulerIntervalMs, double utilizationPct, double minUtilizationPct, double maxUtilizationPct,
            String dataQuality, long nowMs,
            /** 本轮「应该」产出结论的对象数（持仓币 + 在册机器人）。 */
            int expectedObjects,
            /** 本轮「实际」产出结论的对象数（至少有一条规则落库）。 */
            int checkedObjects) {

        /** 兼容构造：不传覆盖统计时按「全覆盖」处理，不让老调用方凭空报警。 */
        public SystemContext(double worstMarketLagRatio, long apiMarketTotal, long apiMarketFail,
                long apiTradeTotal, long apiTradeFail, long runningBackfills, long schedulerLagMs,
                long schedulerIntervalMs, double utilizationPct, double minUtilizationPct,
                double maxUtilizationPct, String dataQuality, long nowMs) {
            this(worstMarketLagRatio, apiMarketTotal, apiMarketFail, apiTradeTotal, apiTradeFail,
                    runningBackfills, schedulerLagMs, schedulerIntervalMs, utilizationPct, minUtilizationPct,
                    maxUtilizationPct, dataQuality, nowMs, 0, 0);
        }

        public double marketFailRate() {
            return apiMarketTotal <= 0L ? 0d : (double) apiMarketFail / apiMarketTotal;
        }

        public double tradeFailRate() {
            return apiTradeTotal <= 0L ? 0d : (double) apiTradeFail / apiTradeTotal;
        }

        /** 漏检数量；没有声明应检对象时返回 0（表示「不知道」，不当作漏检）。 */
        public int missingObjects() {
            if (expectedObjects <= 0) {
                return 0;
            }
            return Math.max(0, expectedObjects - checkedObjects);
        }
    }

    /** 跑完五条系统层规则。 */
    public static List<RuleResult> evaluate(SystemContext ctx) {
        List<RuleResult> out = new ArrayList<>();
        out.add(marketDataFresh(ctx));
        out.add(apiErrorRate(ctx));
        out.add(scheduler(ctx));
        out.add(utilization(ctx));
        out.add(objectCoverage(ctx));
        return out;
    }

    /**
     * M2/M3 覆盖自检：应检对象与实际产出结论的对象对不上就报。
     *
     * <p>为什么单独成一条规则：其余所有规则都只能证明「我看到的这些是好的」，没有任何一条能证明
     * 「我没有漏看」。一个币因为采集异常被整轮跳过时，页面上表现为「它没有问题」——这是这套设计里
     * 唯一会安静地骗人的失败模式。这里把它变成一条显式的结论。</p>
     *
     * <p>只到 WARN，不阻断：漏检意味着「可能有风险没被发现」，而不是「确认有风险」。</p>
     */
    static RuleResult objectCoverage(SystemContext ctx) {
        String id = HealthRules.OBJECT_COVERAGE;
        String kind = HealthObjectKind.SYSTEM;
        int expected = Math.max(0, ctx.expectedObjects());
        int checked = Math.max(0, ctx.checkedObjects());
        int missing = Math.max(0, expected - checked);
        Map<String, Object> metric = RuleResult.map("expectedObjects", expected, "checkedObjects", checked,
                "missingObjects", missing);
        if (expected <= 0) {
            return RuleResult.ok(id, kind, "COVERAGE", "本轮没有需要检查的对象", metric);
        }
        if (missing <= 0) {
            return RuleResult.ok(id, kind, "COVERAGE",
                    String.format(java.util.Locale.ROOT, "应检 %d 个对象，全部产出结论", expected), metric);
        }
        double missingRatio = (double) missing / expected;
        String level = missingRatio >= 0.20d ? HealthLevel.WARN : HealthLevel.WATCH;
        return RuleResult.of(id, kind, "COVERAGE", level, ctx.dataQuality(), Double.NaN, Double.NaN,
                String.format(java.util.Locale.ROOT, "应检 %d 个对象，只有 %d 个产出结论，漏检 %d 个（%.0f%%）",
                        expected, checked, missing, missingRatio * 100d),
                metric);
    }

    /**
     * 行情滞后。
     *
     * <p>口径是「该币自身 K 线间隔相对自身惯常间隔的倍数」，不是「距离现在多少秒」。
     * 后者对低频币（4H 线）必然误报，对高频币又太宽松。这里用最差的那个币代表全局。</p>
     */
    static RuleResult marketDataFresh(SystemContext ctx) {
        String id = HealthRules.MARKET_DATA_FRESH;
        String kind = HealthObjectKind.SYSTEM;
        double ratio = ctx.worstMarketLagRatio();
        Map<String, Object> metric = RuleResult.map("worstLagRatio", ratio, "limit", MARKET_LAG_MULTIPLE);
        if (!Double.isFinite(ratio) || ratio < 0d) {
            return RuleResult.ok(id, kind, "MARKET", "没有需要校验的币", metric);
        }
        if (ratio <= MARKET_LAG_MULTIPLE) {
            return RuleResult.ok(id, kind, "MARKET", "最差滞后 " + round(ratio) + " 倍惯常间隔，在限内", metric);
        }
        // 行情滞后本身不动仓位：它只是说明这一轮看到的价格可能旧了。
        return RuleResult.of(id, kind, "MARKET", HealthLevel.WATCH, DataQuality.DELAYED, Double.NaN, Double.NaN,
                "有币的行情滞后达 " + round(ratio) + " 倍惯常间隔，本轮所有判断的可信度下降", metric);
    }

    /**
     * 接口错误率。
     *
     * <p>交易类接口失败到两成，意味着「该止损时可能发不出单」，这才允许阻断。
     * 行情类失败只降可信度——数据旧不等于仓位危险，用旧数据下结论才是。</p>
     */
    static RuleResult apiErrorRate(SystemContext ctx) {
        String id = HealthRules.API_ERROR_RATE;
        String kind = HealthObjectKind.SYSTEM;
        double market = ctx.marketFailRate();
        double trade = ctx.tradeFailRate();
        Map<String, Object> metric = RuleResult.map("marketFailRate", market, "marketTotal", ctx.apiMarketTotal(),
                "tradeFailRate", trade, "tradeTotal", ctx.apiTradeTotal(),
                "tradeBlockThreshold", API_TRADE_FAIL_BLOCK);
        if (ctx.apiTradeTotal() <= 0L && ctx.apiMarketTotal() <= 0L) {
            return RuleResult.ok(id, kind, "API", "本轮无上游调用记录", metric);
        }
        if (trade > API_TRADE_FAIL_BLOCK) {
            return RuleResult.of(id, kind, "API", HealthLevel.WARN, DataQuality.GOOD, Double.NaN, Double.NaN,
                    "交易类接口失败率 " + round(trade * 100d) + "% 超过 " + round(API_TRADE_FAIL_BLOCK * 100d)
                            + "%，该动手时可能发不出单，停止新开仓", metric);
        }
        if (market > API_MARKET_FAIL_WARN) {
            return RuleResult.of(id, kind, "API", HealthLevel.WATCH, DataQuality.DELAYED, Double.NaN, Double.NaN,
                    "行情类接口失败率 " + round(market * 100d) + "%，本轮价格数据可能不完整（不阻断交易）", metric);
        }
        return RuleResult.ok(id, kind, "API", "接口状态正常", metric);
    }

    /** 体检自身是否还在跑。停摆的体检会「看起来一切正常」，这是最危险的一种正常。 */
    static RuleResult scheduler(SystemContext ctx) {
        String id = HealthRules.SHADOW_SCHEDULER;
        String kind = HealthObjectKind.SYSTEM;
        long interval = ctx.schedulerIntervalMs() > 0L ? ctx.schedulerIntervalMs() : 60_000L;
        long lag = ctx.schedulerLagMs();
        Map<String, Object> metric = RuleResult.map("lagMs", lag, "intervalMs", interval,
                "multiple", interval > 0 ? (double) lag / interval : 0d);
        if (lag < 0L) {
            return RuleResult.ok(id, kind, "SCHEDULER", "尚无体检记录", metric);
        }
        double multiple = (double) lag / interval;
        if (multiple <= SCHEDULER_LAG_MULTIPLE) {
            return RuleResult.ok(id, kind, "SCHEDULER", "上次体检距今 " + round(multiple) + " 个周期", metric);
        }
        return RuleResult.of(id, kind, "SCHEDULER", HealthLevel.WARN, DataQuality.GOOD, Double.NaN, Double.NaN,
                "体检已停摆 " + round(multiple) + " 个周期，期间的状态全是旧的", metric);
    }

    /**
     * 保证金利用率。
     *
     * <p>这条规则本身有争议：利用率高既可能是「满仓危险」，也可能是「资金效率高」。
     * 所以它只作为展示，blocking 恒为 false，且只写建议不写结论。</p>
     */
    static RuleResult utilization(SystemContext ctx) {
        String id = HealthRules.UTILIZATION;
        String kind = HealthObjectKind.SYSTEM;
        double util = ctx.utilizationPct();
        double min = ctx.minUtilizationPct();
        double max = ctx.maxUtilizationPct();
        Map<String, Object> metric = RuleResult.map("utilizationPct", util, "minPct", min, "maxPct", max);
        if (!Double.isFinite(util) || util < 0d) {
            return RuleResult.ok(id, kind, "ACCOUNT", "缺少利用率数据", metric);
        }
        if (util > max) {
            return RuleResult.of(id, kind, "ACCOUNT", HealthLevel.WATCH, DataQuality.GOOD, Double.NaN, Double.NaN,
                    "保证金占权益 " + round(util) + "% 高于建议上限 " + round(max) + "%，缓冲偏薄", metric);
        }
        if (util < min) {
            return RuleResult.of(id, kind, "ACCOUNT", HealthLevel.OK, DataQuality.GOOD, Double.NaN, Double.NaN,
                    "保证金占权益 " + round(util) + "% 低于建议下限 " + round(min) + "%，资金闲置（非风险）", metric);
        }
        return RuleResult.ok(id, kind, "ACCOUNT", "保证金占权益 " + round(util) + "%", metric);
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

