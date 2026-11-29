package com.okexalpha.strategy.health;

/** 健康度检查对象的类型。 */
public final class HealthObjectKind {

    /** 单个合约（按币聚合：永续持仓 + 该币上的所有机器人）。 */
    public static final String COIN = "COIN";

    /** 单个马丁机器人实例。 */
    public static final String BOT = "BOT";

    /** 组合层（跨币敞口、簇集中度、账户回撤）。 */
    public static final String PORTFOLIO = "PORTFOLIO";

    /** 系统层（数据新鲜度、接口错误率、调度器、限速）。 */
    public static final String SYSTEM = "SYSTEM";

    private HealthObjectKind() {
    }
}

