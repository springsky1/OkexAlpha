package com.okexalpha.strategy.health;

/**
 * 处置动作分级。
 *
 * <p>分级的意义在于「可以只做一半」：发现风险并不等于要立刻平仓。旧实现的缺点正在这里——
 * 只有「什么都不做」和「全部平掉」两档，于是任何一点抖动都被迫在误杀与漏报之间二选一。</p>
 *
 * <p>{@code BLOCK_NEW} 之所以要单列，是因为马丁机器人的风险几乎都来自「继续加仓」：
 * 已经成交的层位是沉没的，真正让亏损失控的是下跌途中还在往下加。
 * 挡住新增风险敞口，往往比平掉已有仓位更有效、代价也更小。</p>
 */
public final class HealthAction {

    /** 只通知，不动仓位也不动挂单。 */
    public static final String NOTIFY = "NOTIFY";

    /** 只阻断新开仓（含阻断新的加仓单），已有仓位与挂单保持不动。 */
    public static final String BLOCK_NEW = "BLOCK_NEW";

    /** 减半。需要能按最小下单量折算，折不动就降级为 BLOCK_NEW。 */
    public static final String REDUCE_HALF = "REDUCE_HALF";

    /** 全部平掉。这是不可逆动作，必须双确认。 */
    public static final String CLOSE_ALL = "CLOSE_ALL";

    private HealthAction() {
    }

    public static int rank(String action) {
        if (CLOSE_ALL.equals(action)) {
            return 3;
        }
        if (REDUCE_HALF.equals(action)) {
            return 2;
        }
        if (BLOCK_NEW.equals(action)) {
            return 1;
        }
        return 0;
    }

    /** 取更保守的动作。 */
    public static String max(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
    }

    /** 把动作压到不超过 {@code cap}。 */
    public static String cap(String action, String cap) {
        return rank(action) <= rank(cap) ? action : cap;
    }

    public static boolean mutatesPosition(String action) {
        return REDUCE_HALF.equals(action) || CLOSE_ALL.equals(action);
    }
}

