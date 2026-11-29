package com.okexalpha.strategy.health;

import tools.jackson.databind.JsonNode;

/**
 * 把「建仓参数快照」还原成 {@link StressEngine.Plan}。
 *
 * <p>这一层必须单独存在，因为官方 create 响应与本地快照里的数字是<b>字符串</b>
 * （MartingaleBotService 用 fmt() 写入），而 StressEngine 要的是 double。
 * 若在规则层随手强转，一个 NumberFormatException 就会被吞成「无计划」，
 * 于是所有与机器人相关的规则一起退化成 OK —— 这是本系统最危险的失败模式：
 * 不是报警误杀，而是静默失明。</p>
 *
 * <p>口径约定（与 MartingaleBotService.plan() 一一对应）：</p>
 * <ul>
 *   <li>initOrdAmt / safetyOrdAmt 是<b>保证金</b>，stress 的 initMarginUsd / safetyMarginUsd 同口径；</li>
 *   <li>pxSteps / tpPct / slPct 是<b>价格百分比的小数</b>（0.01 = 1%），与官方 v5 一致；</li>
 *   <li>pxStepsMult 缺省 1（等差层位）；volMult 缺省 1（等额加仓）。</li>
 * </ul>
 */
public final class HealthPlanMath {

    private HealthPlanMath() {
    }

    /**
     * 还原层位计划。
     *
     * @param instId   合约 ID
     * @param params   参数快照（官方 create 的 params 字段或本地 params_snapshot）
     * @param anchorPx 层位锚点价（首单成交均价）；非正数时返回 null
     * @return 计划；参数不足以构成可用计划时返回 {@code null}（由上层判 UNKNOWN，不判风险）
     */
    public static StressEngine.Plan planFromSnapshot(String instId, JsonNode params, double anchorPx) {
        if (params == null || params.isNull() || params.isMissingNode() || !(anchorPx > 0d)
                || !Double.isFinite(anchorPx)) {
            return null;
        }
        Double leverage = num(params, "leverage");
        Double initMargin = num(params, "initOrdAmt");
        Double ctVal = num(params, "ctVal");
        if (leverage == null || !(leverage > 0d) || initMargin == null || !(initMargin > 0d) || ctVal == null) {
            return null;
        }
        String direction = text(params, "direction");
        boolean longSide = !"short".equalsIgnoreCase(direction);
        int maxSafetyOrds = (int) Math.max(0d, Math.min(50d, numOr(params, "maxSafetyOrds", 0d)));
        double safetyMargin = numOr(params, "safetyOrdAmt", initMargin);
        double pxSteps = numOr(params, "pxSteps", 0d);
        double pxStepsMult = numOr(params, "pxStepsMult", 1d);
        double volMult = numOr(params, "volMult", 1d);
        double tpPct = tpPct(params, anchorPx);
        double slPct = numOr(params, "slPct", 0d);
        return new StressEngine.Plan(instId, longSide, leverage, initMargin, safetyMargin, maxSafetyOrds,
                pxSteps, pxStepsMult <= 0d ? 1d : pxStepsMult, volMult <= 0d ? 1d : volMult,
                tpPct, slPct, ctVal, anchorPx, anchorPx);
    }

    /**
     * 还原层位计划，并允许把「当前标记价」与「层位锚点价」分开传。
     *
     * <p>锚点价必须是首单成交价（加仓层位由它推出来），标记价只用于计算距离。
     * 两者混用会让「已经跌了一段」的机器人把层位整体平移，层位对齐检验就失效了。</p>
     */
    public static StressEngine.Plan planFromSnapshot(String instId, JsonNode params, double anchorPx, double markPx) {
        StressEngine.Plan base = planFromSnapshot(instId, params, anchorPx);
        if (base == null) {
            return null;
        }
        if (!(markPx > 0d) || !Double.isFinite(markPx)) {
            return base;
        }
        return new StressEngine.Plan(base.instId(), base.longSide(), base.leverage(), base.initMarginUsd(),
                base.safetyMarginUsd(), base.maxSafetyOrds(), base.pxSteps(), base.pxStepsMult(), base.volMult(),
                base.tpPct(), base.slPct(), base.ctVal(), base.anchorPx(), markPx);
    }

    /** 取数字字段；支持字符串（本地快照）与数值（官方响应）两种写法。缺失或非法返回 null。 */
    public static Double num(JsonNode params, String field) {
        if (params == null) {
            return null;
        }
        JsonNode node = params.get(field);
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isNumber()) {
            double value = node.asDouble();
            return Double.isFinite(value) ? value : null;
        }
        String raw = node.asString("");
        if (raw.isBlank()) {
            return null;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** 取数字字段，缺失时用默认值。 */
    public static double numOr(JsonNode params, String field, double fallback) {
        Double value = num(params, field);
        return value == null ? fallback : value;
    }

    /** 取文本字段，缺失时返回空串。 */
    public static String text(JsonNode params, String field) {
        if (params == null) {
            return "";
        }
        JsonNode node = params.get(field);
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "";
        }
        return node.asString("").trim();
    }

    /**
     * 止盈换算成价格百分比小数。
     *
     * <p>两种来源，两种口径，必须分清：</p>
     * <ul>
     *   <li>{@code tpPct}：本地建仓时写的<b>比例</b>（0.02 = 2%），直接用；</li>
     *   <li>{@code tpPrice}：官方 ongoing-list 回传的 {@code tpPriceRange}，是<b>价格</b>。
     *       按官方定义 {@code tpPriceRange ≈ 持仓均价 × (1 ± tpPct)}（多减空加），
     *       所以 {@code tpPct = |tpPrice / anchorPx - 1|}。</li>
     * </ul>
     *
     * <p>为什么不能把 tpPrice 直接当 tpPct 用：价格量级（0.83 / 2.12 / 1365）与比例量级（0.003 / 0.02）
     * 之间差着好几个数量级，混用会让「止盈盖不住成本」这条规则永远判定安全——静默失明。</p>
     *
     * <p>两侧都缺时返回 0（规则层把 0 视为「没有止盈」，判 OK 而不是猜一个）。</p>
     */
    public static double tpPct(JsonNode params, double anchorPx) {
        Double ratio = num(params, "tpPct");
        if (ratio != null) {
            return ratio > 0d ? ratio : 0d;
        }
        Double price = num(params, "tpPrice");
        if (price == null || !(price > 0d) || !(anchorPx > 0d) || !Double.isFinite(anchorPx)) {
            return 0d;
        }
        double fraction = Math.abs(price / anchorPx - 1d);
        return Double.isFinite(fraction) ? fraction : 0d;
    }
}
