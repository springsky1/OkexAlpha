package com.okexalpha.strategy.health;

/**
 * 健康度级别。
 *
 * <p>刻意用字符串常量而不是 enum：数据库里 level 列是 text、前端要直接展示、
 * 旧引擎已经用 OK/WARN/FAIL 三个值写库，混用 enum 会在序列化边界上反复转换。</p>
 *
 * <p>新增 UNKNOWN 是本层最重要的语义修正：旧实现里「算不出来」被写成 OK（假装健康）
 * 或写成 FAIL（误杀）。UNKNOWN 只能由「数据不可用」产生，绝不由「计算失败」产生——
 * 计算失败说明规则本身有 bug，那是要修代码，不是要报警。</p>
 */
public final class HealthLevel {

    public static final String OK = "OK";
    public static final String WATCH = "WATCH";
    public static final String WARN = "WARN";
    public static final String CRITICAL = "CRITICAL";
    public static final String UNKNOWN = "UNKNOWN";

    private HealthLevel() {
    }

    /** 严重度排序：数值越大越严重。UNKNOWN 排在 OK 之上、WATCH 之下——它需要被看见，但不该压过真实风险。 */
    public static int severity(String level) {
        if (CRITICAL.equals(level)) {
            return 4;
        }
        if (WARN.equals(level)) {
            return 3;
        }
        if (WATCH.equals(level)) {
            return 2;
        }
        if (UNKNOWN.equals(level)) {
            return 1;
        }
        return 0;
    }

    /** 取两者中更严重的一个；null 视为 OK。 */
    public static String max(String a, String b) {
        return severity(a) >= severity(b) ? (a == null ? OK : a) : b;
    }

    /** 把级别压到不超过 {@code cap}。用于数据质量降级（如 PARTIAL 时最高只到 WARN）。 */
    public static String cap(String level, String cap) {
        return severity(level) <= severity(cap) ? level : cap;
    }

    /** 是否达到需要人工/自动处置的程度（WARN 及以上）。 */
    public static boolean actionable(String level) {
        return severity(level) >= 3;
    }

    /** 是否应在门禁层阻断新开仓（只有 CRITICAL 会）。 */
    public static boolean blocksTrading(String level) {
        return CRITICAL.equals(level);
    }

    public static boolean known(String level) {
        return OK.equals(level) || WATCH.equals(level) || WARN.equals(level) || CRITICAL.equals(level)
                || UNKNOWN.equals(level);
    }
}

