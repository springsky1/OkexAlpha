package com.okexalpha.strategy.health;

/**
 * 动作后冷却（G4）：同一次处置做完之后，在冷却窗口内不再对它重复动手。
 *
 * <p>为什么必须要有：价格继续朝不利方向走时，每一轮体检都会重新判出「该处置」，于是同一个仓位
 * 会被连续处置——减半变成连减、平仓变成反复下的单。冷却把「同一对象的处置」从流变成一次性动作，
 * 代价是窗口内新出现的风险只能靠更严重的级别（或人工）突破，所以窗口必须短于风险恶化所需时间。</p>
 *
 * <p>纯函数，不碰数据库、不读时钟：调用方负责查「上次动作时刻」和「现在几点」，
 * 这样冷却逻辑可以在单测里把时间拨到任意一分钟，不必等 30 分钟真实时间过去。</p>
 */
public final class ActionCooldown {

    /** 默认冷却 30 分钟：短于一次马丁层位被击穿的典型间隔，长于体检的两轮间隔。 */
    public static final long DEFAULT_COOLDOWN_MS = 30L * 60_000L;

    private ActionCooldown() {
    }

    /**
     * 该对象是否还在冷却窗口内。
     *
     * @param lastActionAtMs 上次动作的时刻（epoch ms）；<=0 表示从未动作
     * @param nowMs          当前时刻（epoch ms）
     * @param cooldownMs     冷却窗口；<=0 视为不冷却
     */
    public static boolean active(long lastActionAtMs, long nowMs, long cooldownMs) {
        if (lastActionAtMs <= 0L || cooldownMs <= 0L) {
            return false;
        }
        long elapsed = nowMs - lastActionAtMs;
        // 时钟回拨（NTP 校正、夏令时切换）会算出负的 elapsed：此时按「刚动作过」处理，宁可不动手。
        if (elapsed < 0L) {
            return true;
        }
        return elapsed < cooldownMs;
    }

    /** 冷却解除的时刻；从未动作或不需要冷却时返回 0。 */
    public static long untilMs(long lastActionAtMs, long cooldownMs) {
        if (lastActionAtMs <= 0L || cooldownMs <= 0L) {
            return 0L;
        }
        return lastActionAtMs + cooldownMs;
    }
}