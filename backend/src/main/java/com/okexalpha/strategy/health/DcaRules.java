package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 马丁机器人（contract_dca）的体检规则。
 *
 * <p>这一层与按币层的分工很清楚：按币层看「这个币现在危不危险」，本层看「这台机器人设得对不对、
 * 现在跑得对不对」。后者是马丁独有的风险来源——同一枚币上，一个层距 0.5%、止损 3% 的机器人
 * 和一个层距 5%、止损 30% 的机器人，风险完全不同，而这跟币本身的状态无关。</p>
 *
 * <p>三条「立即判定」的规则放在最前面：{@link #unprotected}、{@link #stopTooTight}、{@link #fillAnomaly}。
 * 它们命中的是逻辑矛盾或客观事实，不涉及概率，因此不参与持续性确认——
 * 「止损永远轮不到执行」这种事，第一轮看出来就不需要再观察三轮。
 * 但立即判定不等于可以误判：它们的判据都只有一条，且必须有完整的层位计划才成立。</p>
 */
public final class DcaRules {

    /** 层距过密：小于该倍数说明一小时就可能连吃好几层。 */
    public static final double STEPS_IN_SIGMA_MIN = 0.5d;

    /** 层距过疏：大于该倍数说明层位远到几乎永不成交。 */
    public static final double STEPS_IN_SIGMA_MAX = 3d;

    /** 止盈至少覆盖成本的倍数。 */
    public static final double TP_COST_MULTIPLE = 3d;

    /** 成交价相对理论层位的最大容许偏差。 */
    public static final double FILL_TOLERANCE = 0.20d;

    /** 继续逆行导致强平的概率阈值（与按币层同口径）。 */
    public static final double P_SURVIVAL_CRITICAL = 0.05d;
    public static final double P_SURVIVAL_WARN = 0.02d;

    private DcaRules() {
    }

    /** 跑完这台机器人的全部规则。 */
    public static List<RuleResult> evaluate(BotContext ctx) {
        List<RuleResult> out = new ArrayList<>();
        out.add(unprotected(ctx));
        out.add(stopTooTight(ctx));
        out.add(ladderTruncated(ctx));
        out.add(fillAnomaly(ctx));
        out.add(survival(ctx));
        out.add(layerFit(ctx));
        out.add(tpFit(ctx));
        out.add(budget(ctx));
        out.add(stateStuck(ctx));
        out.add(vanished(ctx));
        out.add(paramDrift(ctx));
        out.add(orphan(ctx));
        return out;
    }

    // ---------------------------------------------------------------- 逻辑矛盾（立即）

    /**
     * 止损永远轮不到执行。
     *
     * <p>多头且加满仓后强平价仍高于止损价：价格会先被强平，止损单永远不触发。
     * 这不是「风险高」，而是「风控设计失效」——所以它跳过持续性确认，命中即 CRITICAL。
     * 反过来说，判据也必须严：只有在层位计划完整、且强平价与止损价都算得出来时才允许下结论。</p>
     */
    static RuleResult unprotected(BotContext ctx) {
        String id = HealthRules.DCA_UNPROTECTED;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "缺少层位计划，无法判断止损是否有效", Map.of());
        }
        if (!(ctx.plan().slPct() > 0d)) {
            // 没有止损就谈不上「止损失效」，不能报不一致；但也不能报 OK——裸仓的风险边界只剩强平。
            return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WATCH, ctx.dataQuality(), Double.NaN,
                    Double.NaN, "该机器人未设止损，强平价是唯一的风险边界",
                    RuleResult.map("slPct", ctx.plan().slPct()));
        }
        StressEngine.Result stress = StressEngine.stress(ctx.plan(), ctx.mmrLookup());
        if (!stress.usable() || stress.allFilled() == null) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "层位计划不可用，无法判断止损是否有效", Map.of());
        }
        Map<String, Object> metric = RuleResult.map("liqPxAllFilled", stress.allFilled().liqPx(),
                "stopPxAllFilled", stress.allFilled().stopPx(), "avgPxAllFilled", stress.allFilled().avgPx(),
                "leverage", ctx.plan().leverage(), "slPct", ctx.plan().slPct(), "longSide", ctx.plan().longSide());
        if (!stress.liquidationBeforeStop()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "加满仓后止损仍先于强平触发", metric);
        }
        return new RuleResult(id, kind, ctx.algoId(), HealthLevel.CRITICAL, DataQuality.GOOD, true, Double.NaN,
                Double.NaN,
                "加满仓后强平价 " + fmt(stress.allFilled().liqPx()) + " 已在止损价 "
                        + fmt(stress.allFilled().stopPx()) + " 之前，止损永远不会触发", metric);
    }

    /** 止损紧到第一层就结束：加仓层位形同虚设。 */
    static RuleResult stopTooTight(BotContext ctx) {
        String id = HealthRules.DCA_STOP_TOO_TIGHT;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null || !(ctx.plan().slPct() > 0d)) {
            return RuleResult.ok(id, kind, ctx.algoId(), "无止损或无计划，不适用", Map.of());
        }
        StressEngine.Result stress = StressEngine.stress(ctx.plan(), ctx.mmrLookup());
        if (!stress.usable()) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "层位计划不可用", Map.of());
        }
        Map<String, Object> metric = RuleResult.map("layersUsable", stress.layersUsable(),
                "totalLayers", stress.fills().size(), "pxSteps", ctx.plan().pxSteps(), "slPct", ctx.plan().slPct());
        if (stress.layersUsable() > 1) {
            return RuleResult.ok(id, kind, ctx.algoId(), "止损之前可用 " + stress.layersUsable() + " 层", metric);
        }
        return new RuleResult(id, kind, ctx.algoId(), HealthLevel.CRITICAL, DataQuality.GOOD, false, Double.NaN,
                Double.NaN, "首层成交后止损价已越过第 2 层触发价，加仓层位全部无效", metric);
    }

    /** 层位被止损截断（可用层数少于配置层数，但还没到「一层都不剩」的严重程度）。 */
    static RuleResult ladderTruncated(BotContext ctx) {
        String id = HealthRules.DCA_LADDER_TRUNCATED;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null || !(ctx.plan().slPct() > 0d)) {
            return RuleResult.ok(id, kind, ctx.algoId(), "无止损或无计划，层位不会被止损截断", Map.of());
        }
        StressEngine.Result stress = StressEngine.stress(ctx.plan(), ctx.mmrLookup());
        if (!stress.usable()) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "层位计划不可用", Map.of());
        }
        int usable = stress.layersUsable();
        int total = stress.fills().size();
        Map<String, Object> metric = RuleResult.map("layersUsable", usable, "totalLayers", total,
                "unusedFraction", total > 0 ? (double) (total - usable) / total : 0d);
        if (usable >= total) {
            return RuleResult.ok(id, kind, ctx.algoId(), "全部 " + total + " 层都可用", metric);
        }
        // 只有 1 层可用已被 STOP_TOO_TIGHT 以 CRITICAL 报过，这里避免重复升级。
        String level = usable <= 1 ? HealthLevel.WARN : HealthLevel.WATCH;
        return RuleResult.of(id, kind, ctx.algoId(), level, ctx.dataQuality(), Double.NaN, Double.NaN,
                "配置 " + total + " 层，止损之前只有 " + usable + " 层能成交（第 " + (usable + 1)
                        + " 层的触发价低于上一层成交后的止损价）", metric);
    }

    /**
     * 成交价偏离理论层位。
     *
     * <p>两个作用：一是发现异常成交（滑点、部分成交、人工干预），
     * 二是对「层位等差」这个全系统赖以成立的核心假设做在线检验。
     * 一旦层距规则解释不了实际成交价，所有基于层位重建的压力推演都得打问号。</p>
     */
    static RuleResult fillAnomaly(BotContext ctx) {
        String id = HealthRules.DCA_FILL_ANOMALY;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null || ctx.subOrderFills() == null || ctx.subOrderFills().isEmpty()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "尚无加仓成交，无法检验层位对齐",
                    RuleResult.map("fills", 0));
        }
        List<StressEngine.LayerFill> layers = StressEngine.layers(ctx.plan());
        double worst = 0d;
        int worstLayer = -1;
        int checked = 0;
        for (int i = 0; i < ctx.subOrderFills().size() && i + 1 < layers.size(); i++) {
            Double fill = ctx.subOrderFills().get(i);
            if (fill == null || !(fill > 0d)) {
                continue;
            }
            double target = layers.get(i + 1).price();
            if (!(target > 0d)) {
                continue;
            }
            double dev = Math.abs(fill - target) / target;
            checked++;
            if (dev > worst) {
                worst = dev;
                worstLayer = i + 2;
            }
        }
        Map<String, Object> metric = RuleResult.map("checkedFills", checked, "worstDeviation", worst,
                "worstLayer", worstLayer);
        if (checked == 0) {
            return RuleResult.ok(id, kind, ctx.algoId(), "无可比的层位成交", metric);
        }
        if (worst <= FILL_TOLERANCE) {
            return RuleResult.ok(id, kind, ctx.algoId(), "最大偏离 " + round(worst * 100d) + "%，层位假设成立", metric);
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "第 " + worstLayer + " 层实际成交价偏离理论层位 " + round(worst * 100d) + "%（上限 "
                        + round(FILL_TOLERANCE * 100d) + "%）", metric);
    }

    // ---------------------------------------------------------------- 生存能力

    /**
     * 继续逆行多少会爆。
     *
     * <p>与按币层的距强平不同，这里用的是「逐层推进」后的强平价：马丁的强平价不是静止的，
     * 它随着成交推进而移动。这条规则回答的是「真正危险的那个位置」离现在有多远。</p>
     */
    static RuleResult survival(BotContext ctx) {
        String id = HealthRules.DCA_SURVIVAL;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "缺少层位计划，无法做生存推演", Map.of());
        }
        StressEngine.Result stress = StressEngine.stress(ctx.plan(), ctx.mmrLookup());
        if (!stress.usable()) {
            // 算不出来 ≠ 不会爆。算不出来只能 UNKNOWN，否则「采集失败」会被读成「很安全」。
            return RuleResult.unknown(id, kind, ctx.algoId(), "层位计划不可用，无法推演强平距离", Map.of());
        }
        if (!Double.isFinite(stress.breakMovePct())) {
            return RuleResult.ok(id, kind, ctx.algoId(), "继续逆行到腰斩都触发不了强平",
                    RuleResult.map("breakMovePct", stress.breakMovePct()));
        }
        double sigma = ctx.profile() == null ? 0d : ctx.profile().sigma1hFrac();
        double k = ProbMath.k(stress.breakMovePct(), sigma, ProbMath.DEFAULT_HORIZON_HOURS);
        double p = ProbMath.twoSidedTail(k);
        Map<String, Object> metric = RuleResult.map("breakMovePct", stress.breakMovePct() * 100d,
                "k", k, "p", p, "sigma1hPct", sigma * 100d, "layersUsable", stress.layersUsable(),
                "liqPxAllFilled", stress.allFilled() == null ? null : stress.allFilled().liqPx(),
                "markPx", ctx.plan().markPx());
        if (Double.isNaN(p)) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "该币波动率不可用，无法把生存距离折成概率", metric);
        }
        String level = p >= P_SURVIVAL_CRITICAL ? HealthLevel.CRITICAL
                : p >= P_SURVIVAL_WARN ? HealthLevel.WARN : HealthLevel.OK;
        return RuleResult.of(id, kind, ctx.algoId(), level, ctx.dataQuality(), k, p,
                "继续逆行 " + round(stress.breakMovePct() * 100d) + "% 会触发强平，未来 4 小时概率 "
                        + round(p * 100d) + "%", metric);
    }

    // ---------------------------------------------------------------- 参数合理性

    /** 层距与本币波动是否匹配：太密则子弹一小时内打光，太疏则永不成交。 */
    static RuleResult layerFit(BotContext ctx) {
        String id = HealthRules.DCA_LAYER_FIT;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "缺少层位计划", Map.of());
        }
        double sigma = ctx.profile() == null ? 0d : ctx.profile().sigma1hFrac();
        if (!(sigma > 0d)) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "该币波动率不可用，无法判断层距是否合适",
                    RuleResult.map("pxSteps", ctx.plan().pxSteps()));
        }
        double ratio = StressEngine.stepsInSigma(ctx.plan(), sigma);
        double hours = StressEngine.expectedFillHours(ctx.plan(), sigma);
        Map<String, Object> metric = RuleResult.map("pxSteps", ctx.plan().pxSteps(), "sigma1hPct", sigma * 100d,
                "stepsInSigma", ratio, "expectedFillHours", hours, "maxSafetyOrds", ctx.plan().maxSafetyOrds());
        if (ratio < STEPS_IN_SIGMA_MIN) {
            return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), ratio, Double.NaN,
                    "层距仅 " + round(ratio) + " 倍 1 小时波动，预计 " + round(hours) + " 小时就会打满全部层位", metric);
        }
        if (ratio > STEPS_IN_SIGMA_MAX) {
            return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WATCH, ctx.dataQuality(), ratio, Double.NaN,
                    "层距达 " + round(ratio) + " 倍 1 小时波动，预计 " + round(hours) + " 小时才可能打满（接近永不成交）",
                    metric);
        }
        return RuleResult.ok(id, kind, ctx.algoId(), "层距 " + round(ratio) + " 倍 1 小时波动，与波动匹配", metric);
    }

    /** 止盈盖不住成本：反复成交只会把本金磨掉。 */
    static RuleResult tpFit(BotContext ctx) {
        String id = HealthRules.DCA_TP_FIT;
        String kind = HealthObjectKind.BOT;
        if (ctx.plan() == null || !(ctx.plan().tpPct() > 0d)) {
            return RuleResult.ok(id, kind, ctx.algoId(), "无计划或无止盈，不适用", Map.of());
        }
        Double spread = ctx.profile() == null ? null : ctx.profile().spreadBpsMed();
        if (spread == null) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "缺少盘口点差样本，无法判断止盈是否盖住成本", Map.of());
        }
        double feeBps = Math.max(0d, ctx.feeTaker()) * 10_000d * 2d;
        double neededBps = TP_COST_MULTIPLE * (feeBps + spread);
        double tpBps = ctx.plan().tpPct() * 10_000d;
        Map<String, Object> metric = RuleResult.map("tpBps", tpBps, "feeBpsRoundTrip", feeBps,
                "spreadMedBps", spread, "neededBps", neededBps);
        if (tpBps >= neededBps) {
            return RuleResult.ok(id, kind, ctx.algoId(), "止盈 " + round(tpBps) + " bps 覆盖成本 " + round(neededBps)
                    + " bps", metric);
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "止盈 " + round(tpBps) + " bps 低于成本的 3 倍（" + round(neededBps) + " bps），反复成交会磨掉本金", metric);
    }

    /** 单币预算：该币所有机器人的投入合计占权益的比例上限（按流动性分层）。 */
    static RuleResult budget(BotContext ctx) {
        String id = HealthRules.DCA_BUDGET;
        String kind = HealthObjectKind.BOT;
        if (!(ctx.accountEquityUsd() > 0d) || !(ctx.expectedInvestmentUsd() > 0d)) {
            return RuleResult.unknown(id, kind, ctx.algoId(), "缺少权益或投入金额，无法校验预算",
                    RuleResult.map("equityUsd", ctx.accountEquityUsd(), "investmentUsd", ctx.expectedInvestmentUsd()));
        }
        double fraction = ctx.expectedInvestmentUsd() / ctx.accountEquityUsd();
        double cap = ctx.maxCoinBudgetFraction() > 0d ? ctx.maxCoinBudgetFraction() : 0.02d;
        Map<String, Object> metric = RuleResult.map("investmentUsd", ctx.expectedInvestmentUsd(),
                "equityUsd", ctx.accountEquityUsd(), "fraction", fraction, "cap", cap,
                "liqTier", ctx.profile() == null ? null : ctx.profile().liqTier());
        if (fraction <= cap) {
            return RuleResult.ok(id, kind, ctx.algoId(), "投入占权益 " + round(fraction * 100d) + "%，上限 "
                    + round(cap * 100d) + "%", metric);
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "投入占权益 " + round(fraction * 100d) + "% 超过该流动性分层上限 " + round(cap * 100d) + "%", metric);
    }

    // ---------------------------------------------------------------- 状态

    /** 机器人状态卡住。 */
    static RuleResult stateStuck(BotContext ctx) {
        String id = HealthRules.DCA_STATE_STUCK;
        String kind = HealthObjectKind.BOT;
        if (!ctx.stateStuck()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "状态正常", RuleResult.map("state",
                    ctx.ledger() == null ? null : ctx.ledger().state()));
        }
        String state = ctx.ledger() == null ? "unknown" : ctx.ledger().state();
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "机器人停在 " + state + " 超过阈值，交易所侧可能卡在某个动作上",
                RuleResult.map("state", state, "stateSince", ctx.ledger() == null ? null : ctx.ledger().stateSince()));
    }

    /** 本地有、官方列表里没有（已过告警阈值）。 */
    static RuleResult vanished(BotContext ctx) {
        String id = HealthRules.DCA_VANISHED;
        String kind = HealthObjectKind.BOT;
        if (!ctx.vanished()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "在官方列表中出现", Map.of());
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "本地记录为运行中，但官方 ongoing 列表已连续缺失超过告警阈值，需人工核对是否已在别处关闭",
                RuleResult.map("state", ctx.ledger() == null ? null : ctx.ledger().state()));
    }

    /** 实际参数与建仓快照不符。 */
    static RuleResult paramDrift(BotContext ctx) {
        String id = HealthRules.DCA_PARAM_DRIFT;
        String kind = HealthObjectKind.BOT;
        if (!ctx.paramsDrift()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "实际参数与建仓快照一致", Map.of());
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "交易所侧参数已与建仓快照不符（" + ctx.paramsDriftDetail()
                        + "），所有按快照做的风险计算都已失效",
                RuleResult.map("drift", ctx.paramsDriftDetail()));
    }

    /** 本地有仓、账本无机器人。 */
    static RuleResult orphan(BotContext ctx) {
        String id = HealthRules.DCA_ORPHAN;
        String kind = HealthObjectKind.BOT;
        if (ctx.hasLedger() || !ctx.holdsAnyPosition()) {
            return RuleResult.ok(id, kind, ctx.algoId(), "有账本记录或没有持仓，不适用", Map.of());
        }
        return RuleResult.of(id, kind, ctx.algoId(), HealthLevel.WARN, ctx.dataQuality(), Double.NaN, Double.NaN,
                "该币有持仓但没有对应的机器人账本记录，仓位处于无人管理状态",
                RuleResult.map("filledNotionalUsd", ctx.filledNotionalUsd()));
    }

    private static String fmt(double v) {
        return String.valueOf(Math.round(v * 100d) / 100d);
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
