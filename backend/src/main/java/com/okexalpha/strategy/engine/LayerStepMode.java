package com.okexalpha.strategy.engine;

/**
 * 加仓触发价的口径：下一层是从「首层入场价」算等差阶梯，还是从「上一层成交价」逐层递推。
 *
 * <p>两种口径在 layerStepPct 小、层数少时差别不大，但层数一多就差一个数量级：</p>
 *
 * <ul>
 *   <li>{@link #RECURSIVE}：第 n+1 层 = 第 n 层成交价 × (1 ∓ step)。本地马丁策略的既有口径
 *       （docs/MARTINGALE-STRATEGY-SPEC.md §2.1 明确要求保持递推，不改）。</li>
 *   <li>{@link #BOT_LADDER}：第 k 层 = 首层入场价 × (1 ∓ k × step)。官方合约马丁机器人
 *       （tradingBot/dca，algoOrdType=contract_dca，pxStepsMult=1 时加仓价差相等）与影子引擎
 *       {@code ShadowEngine#manage} 同口径，因此回测「合约马丁机器人」形态必须用这个口径，
 *       否则回测出来的层位与真实机器人挂单价位对不上。</li>
 * </ul>
 */
public enum LayerStepMode {

    /** 逐层递推（相对上一层成交价）——本地策略默认。 */
    RECURSIVE,

    /** 首层等差（第 k 层 = 首层价 × (1 ∓ k × step)）——OKX 合约马丁机器人口径。 */
    BOT_LADDER;

    public static LayerStepMode of(String name) {
        if (name == null || name.isBlank()) {
            return RECURSIVE;
        }
        String key = name.trim().toUpperCase();
        for (LayerStepMode mode : values()) {
            if (mode.name().equals(key)) {
                return mode;
            }
        }
        return RECURSIVE;
    }
}
