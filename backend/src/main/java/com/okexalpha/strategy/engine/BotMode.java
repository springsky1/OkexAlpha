package com.okexalpha.strategy.engine;

/**
 * 回测的「策略形态」：本地马丁回放，还是 OKX 官方合约马丁机器人（tradingBot/dca，algoOrdType=contract_dca）。
 *
 * <p>形态决定两件事，都关系到回测数字能否代表真实机器人：</p>
 *
 * <ol>
 *   <li>加仓触发口径：机器人是 {@link LayerStepMode#BOT_LADDER}（首层等差），本地默认是
 *       {@link LayerStepMode#RECURSIVE}（逐层递推）。</li>
 *   <li>下单张数：机器人只会下平台最小张数（首单保证金下限 2U，见
 *       {@link ShadowSizing#MIN_DCA_INIT_MARGIN_USD}），因此机器人形态强制 minLotOnly。</li>
 * </ol>
 */
public enum BotMode {

    /** 本地马丁回放（默认，历史行为不变）。 */
    LOCAL,

    /** OKX 合约马丁机器人：首层等差加仓 + 每层只开平台最小张数。 */
    CONTRACT_DCA;

    public static BotMode of(String name) {
        if (name == null || name.isBlank()) {
            return LOCAL;
        }
        String key = name.trim().toUpperCase().replace('-', '_');
        if (key.equals("DCA") || key.equals("BOT") || key.equals("MARTINGALE_BOT")) {
            return CONTRACT_DCA;
        }
        for (BotMode mode : values()) {
            if (mode.name().equals(key)) {
                return mode;
            }
        }
        // 未知形态按本地回放处理：宁可回测口径保守，也不要因为前端传了新字符串就 500
        return LOCAL;
    }

    /** 官方机器人编号（okx /api/v5/tradingBot/dca 的 algoOrdType），本地形态为 null。 */
    public String algoOrdType() {
        return this == CONTRACT_DCA ? "contract_dca" : null;
    }

    public boolean bot() {
        return this == CONTRACT_DCA;
    }

    public LayerStepMode layerStepMode() {
        return bot() ? LayerStepMode.BOT_LADDER : LayerStepMode.RECURSIVE;
    }
}
