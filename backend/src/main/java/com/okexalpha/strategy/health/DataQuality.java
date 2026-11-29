package com.okexalpha.strategy.health;

/**
 * 数据可信度。
 *
 * <p>这是「防误杀」的第一闸：任何一条规则在给出级别之前，先确定它脚下的数据有多可信。
 * 不可信的数据只能产出被压低级别的结论，绝不允许直接把仓位判成 CRITICAL 去平仓。</p>
 *
 * <p>五级的差别在处置上是有意义的：
 * <ul>
 *   <li>GOOD —— 一切正常，规则结论原样生效；</li>
 *   <li>DELAYED —— 数据没坏只是慢，最高只到 WATCH（慢一天的价格不配触发平仓）；</li>
 *   <li>PARTIAL —— 部分输入缺失，最高只到 WARN，且永不阻断交易；</li>
 *   <li>CONFLICT —— 两个来源互相矛盾（本地与交易所不一致），最高 WARN 且只通知；</li>
 *   <li>UNAVAILABLE —— 什么都取不到，只能产出 UNKNOWN。</li>
 * </ul></p>
 */
public final class DataQuality {

    public static final String GOOD = "GOOD";
    public static final String DELAYED = "DELAYED";
    public static final String PARTIAL = "PARTIAL";
    public static final String CONFLICT = "CONFLICT";
    public static final String UNAVAILABLE = "UNAVAILABLE";

    private DataQuality() {
    }

    public static int rank(String quality) {
        if (GOOD.equals(quality)) {
            return 4;
        }
        if (DELAYED.equals(quality)) {
            return 3;
        }
        if (PARTIAL.equals(quality)) {
            return 2;
        }
        if (CONFLICT.equals(quality)) {
            return 1;
        }
        return 0;
    }

    /** 多个输入的合成可信度取最差的那个：一个输入不可用，整条规则就不可信。 */
    public static String worst(String a, String b) {
        return rank(a) <= rank(b) ? a : b;
    }

    /** 该可信度允许的最高结论级别。 */
    public static String levelCap(String quality) {
        if (UNAVAILABLE.equals(quality)) {
            return HealthLevel.UNKNOWN;
        }
        if (CONFLICT.equals(quality)) {
            return HealthLevel.WARN;
        }
        if (PARTIAL.equals(quality)) {
            return HealthLevel.WARN;
        }
        if (DELAYED.equals(quality)) {
            return HealthLevel.WATCH;
        }
        return HealthLevel.CRITICAL;
    }

    /** 该可信度下是否允许把结论用于阻断交易。 */
    public static boolean allowsBlocking(String quality) {
        return GOOD.equals(quality);
    }

    public static String capLevel(String level, String quality) {
        return HealthLevel.cap(level, levelCap(quality));
    }
}

