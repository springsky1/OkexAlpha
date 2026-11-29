package com.okexalpha.strategy.health;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单条规则的判定结果。
 *
 * <p>字段是刻意这么多余的：一条规则报出来的时候，使用者要能同时知道
 * 「有多严重」（level）、「凭什么这么判」（k / p / metric）、「该不该信」（quality），
 * 以及「能不能据此动手」（blocking）。少任何一项，界面上就只剩一个红点，
 * 人只能盲信或者盲疑，两种都会让告警失去意义。</p>
 *
 * @param ruleId    规则 id，取自 {@link HealthRules}
 * @param objectKind 对象类型（COIN / BOT / PORTFOLIO / SYSTEM）
 * @param objectId  对象标识：币是 instId，机器人是 algoId，组合与系统用固定值
 * @param level     级别（{@link HealthLevel}）
 * @param quality   数据可信度（{@link DataQuality}）
 * @param blocking  是否允许参与交易门禁（只有规则声明 blocking 且 quality=GOOD 才为真）
 * @param kValue    折算后的标准差倍数；不适用时为 NaN
 * @param pValue    折算后的击穿概率；不适用时为 NaN
 * @param message   一句人话，说明发生了什么、下一步该看哪里
 * @param metric    证据明细（距离、阈值、σ、画像版本等），落库为 jsonb
 */
public record RuleResult(String ruleId, String objectKind, String objectId, String level, String quality,
        boolean blocking, double kValue, double pValue, String message, Map<String, Object> metric) {

    public RuleResult {
        if (ruleId == null || ruleId.isBlank()) {
            throw new IllegalArgumentException("ruleId must not be blank");
        }
        level = HealthLevel.known(level) ? level : HealthLevel.UNKNOWN;
        quality = quality == null ? DataQuality.PARTIAL : quality;
        // 不用 Map.copyOf：证据里常有 null（例如「无止损」「无账本」），
        // 而 Map.copyOf 会直接抛 NPE —— 一条规则不该因为想说明「这里没有值」而崩溃。
        metric = metric == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metric));
    }

    public boolean ok() {
        return HealthLevel.OK.equals(level);
    }

    public boolean isUnknown() {
        return HealthLevel.UNKNOWN.equals(level);
    }

    // ---------------------------------------------------------------- 构造入口

    /** 一切正常。仍然产出结果，而不是省略——「检查过且没事」本身就是信息。 */
    public static RuleResult ok(String ruleId, String objectKind, String objectId, String message,
            Map<String, Object> metric) {
        return new RuleResult(ruleId, objectKind, objectId, HealthLevel.OK, DataQuality.GOOD, false, Double.NaN,
                Double.NaN, message, metric);
    }

    /**
     * 按可信度上限自动压级的普通结论。
     *
     * <p>所有规则都应走这个入口，而不是直接 new：这样「数据不干净时不许报 CRITICAL」
     * 就成了构造期的不变量，任何一条新规则都无法绕过它。</p>
     */
    public static RuleResult of(String ruleId, String objectKind, String objectId, String level, String quality,
            double kValue, double pValue, String message, Map<String, Object> metric) {
        String capped = DataQuality.capLevel(level, quality);
        boolean blocking = DataQuality.allowsBlocking(quality) && HealthLevel.blocksTrading(capped)
                && ruleBlocks(ruleId);
        return new RuleResult(ruleId, objectKind, objectId, capped, quality, blocking, kValue, pValue, message, metric);
    }

    /** 数据不可用：只能产出 UNKNOWN。 */
    public static RuleResult unknown(String ruleId, String objectKind, String objectId, String message,
            Map<String, Object> metric) {
        return new RuleResult(ruleId, objectKind, objectId, HealthLevel.UNKNOWN, DataQuality.UNAVAILABLE, false,
                Double.NaN, Double.NaN, message, metric);
    }

    /** 规则本身是否参与门禁（元数据里的 blocking 标志）。 */
    private static boolean ruleBlocks(String ruleId) {
        HealthRule rule = HealthRules.find(ruleId);
        return rule != null && rule.blocking();
    }

    /** 追加一项证据。record 不可变，所以返回新的。 */
    public RuleResult withMetric(String key, Object value) {
        Map<String, Object> merged = new LinkedHashMap<>(metric);
        merged.put(key, value);
        return new RuleResult(ruleId, objectKind, objectId, level, quality, blocking, kValue, pValue, message, merged);
    }

    /** 便捷构造：metric 用成对的 key/value 给出。 */
    public static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return out;
    }
}
