package com.okexalpha.strategy.health;

import java.util.List;

/**
 * 规则目录：所有规则的唯一声明处。
 *
 * <p>为什么要有这张表：健康度的可维护性全靠「规则是数据而不是散落的 if」。有了它，页面能列出全部规则、
 * 能被人工 pin、能统计准确率、能在反事实回放里按 id 比对；没有它，每条规则的名字、阈值理由与是否阻断都散在代码里，
 * 改一次就要翻五个文件。</p>
 *
 * <p>规则 ID 一经上线不可改名：它会进 okx_health_state 的主键与 okx_health_verdict 的历史，
 * 改名等于把所有迟滞状态与准确率历史清零。要调整语义就新增版本号后缀，并保留旧 id 一段时间。</p>
 */
public final class HealthRules {

    // ---------------------------------------------------------------- 仓位（永续）

    public static final String POS_LIQ_PROXIMITY = "POS_LIQ_PROXIMITY";
    public static final String POS_STOP_PROXIMITY = "POS_STOP_PROXIMITY";
    public static final String POS_MARGIN_EROSION = "POS_MARGIN_EROSION";
    public static final String POS_HOLD_TIMEOUT = "POS_HOLD_TIMEOUT";
    public static final String POS_FUNDING_BLEED = "POS_FUNDING_BLEED";
    public static final String POS_LIQUIDITY_DEGRADE = "POS_LIQUIDITY_DEGRADE";
    public static final String POS_PRICE_STALE = "POS_PRICE_STALE";
    public static final String POS_NO_PROTECTION = "POS_NO_PROTECTION";

    // ---------------------------------------------------------------- 马丁机器人

    public static final String DCA_UNPROTECTED = "DCA_UNPROTECTED";
    public static final String DCA_STOP_TOO_TIGHT = "DCA_STOP_TOO_TIGHT";
    public static final String DCA_LADDER_TRUNCATED = "DCA_LADDER_TRUNCATED";
    public static final String DCA_SURVIVAL = "DCA_SURVIVAL";
    public static final String DCA_LAYER_FIT = "DCA_LAYER_FIT";
    public static final String DCA_TP_FIT = "DCA_TP_FIT";
    public static final String DCA_STATE_STUCK = "DCA_STATE_STUCK";
    public static final String DCA_VANISHED = "DCA_VANISHED";
    public static final String DCA_PARAM_DRIFT = "DCA_PARAM_DRIFT";
    public static final String DCA_ORPHAN = "DCA_ORPHAN";
    public static final String DCA_BUDGET = "DCA_BUDGET";
    public static final String DCA_FILL_ANOMALY = "DCA_FILL_ANOMALY";

    // ---------------------------------------------------------------- 组合

    public static final String COIN_EXPOSURE = "COIN_EXPOSURE";
    public static final String CLUSTER_EXPOSURE = "CLUSTER_EXPOSURE";
    public static final String ACCOUNT_DRAWDOWN = "ACCOUNT_DRAWDOWN";

    // ---------------------------------------------------------------- 系统

    public static final String MARKET_DATA_FRESH = "MARKET_DATA_FRESH";
    public static final String API_ERROR_RATE = "API_ERROR_RATE";
    public static final String SHADOW_SCHEDULER = "SHADOW_SCHEDULER";
    public static final String UTILIZATION = "UTILIZATION";
    public static final String OBJECT_COVERAGE = "OBJECT_COVERAGE";

    private HealthRules() {
    }

    /** 全部规则的元数据。顺序即页面展示顺序。 */
    public static List<HealthRule> all() {
        return List.of(
                new HealthRule(POS_LIQ_PROXIMITY, HealthObjectKind.COIN, "MARGIN",
                        "距强平按本币波动折算",
                        "把「还剩几个点」换算成「未来 H 小时内被强平的概率」：k = 距离 / (σ₁ₕ × √H)，P = 2Φ(−k)。同一个 15% 对 BTC 是永不报警、对小币是天天报警，所以阈值必须随币走。",
                        HealthAction.REDUCE_HALF, true, true),
                new HealthRule(POS_STOP_PROXIMITY, HealthObjectKind.COIN, "MARGIN",
                        "距止损的击穿概率",
                        "止损是主动风险边界，它离得越近说明这笔交易离「认赔」越近。用与强平同一套概率折算，避免固定百分比在不同波动的币上失真。",
                        HealthAction.NOTIFY, false, true),
                new HealthRule(POS_MARGIN_EROSION, HealthObjectKind.COIN, "MARGIN",
                        "浮亏相对波动幅度",
                        "把浮亏除以持仓期间本币能走出的典型波动：n = |uPnL%| / (σ₁ₕ × √持仓小时)。n 大于 2 说明亏的已经不像噪声，而是方向错了。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(POS_HOLD_TIMEOUT, HealthObjectKind.COIN, "TREND",
                        "持仓超时且无趋势",
                        "超过计划持有时间仍在手上，且效率比说明价格在原地打转：资金被占用却没有进展。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(POS_FUNDING_BLEED, HealthObjectKind.COIN, "MARGIN",
                        "资金费持续不利",
                        "按当前费率折年化并对照该币自身的历史分位。只在费率处于自身极值附近且即将结算时提示，避免长期持有被慢慢放血。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(POS_LIQUIDITY_DEGRADE, HealthObjectKind.COIN, "LIQUIDITY",
                        "盘口恶化",
                        "点差突然扩到自身历史极值说明此刻成交代价很高。这条规则的作用不是催你平仓，恰恰相反：它要求本轮不许自动平仓——薄盘里市价止损会把滑点亏成比止损本身更大的损失。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(POS_PRICE_STALE, HealthObjectKind.COIN, "DATA",
                        "行情陈旧",
                        "该币自身 K 线的更新间隔超过历史 p99 的三倍。此时任何距离类判断都可能是拿旧价算的，只能报 UNKNOWN，绝不能据此平仓。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(POS_NO_PROTECTION, HealthObjectKind.COIN, "MARGIN",
                        "没有止损的裸仓",
                        "该仓没有止损价，唯一的退出通道是强平价——意味着风险边界不是由你选的，而是由交易所的维持保证金率决定的。"
                                + "真实账户里的手动永续仓都属于这一类：账户持仓接口不带止损，本地也无从得知，所以此处不可能「真的没有止损」，"
                                + "但既然看不到就必须报出来，而不是当作安全。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_UNPROTECTED, HealthObjectKind.BOT, "LAYER_LIMIT",
                        "止损永远轮不到执行",
                        "多头加满仓后的强平价仍高于止损价：价格会先被强平，止损单永远不会触发。这是纯逻辑矛盾，不需要概率也不需要持续性确认，命中即报。",
                        HealthAction.CLOSE_ALL, true, true),
                new HealthRule(DCA_STOP_TOO_TIGHT, HealthObjectKind.BOT, "LAYER_LIMIT",
                        "止损紧到第一层就结束",
                        "首层成交后止损价已经越过第二层触发价，等于这台机器人的加仓层位形同虚设。",
                        HealthAction.NOTIFY, false, true),
                new HealthRule(DCA_LADDER_TRUNCATED, HealthObjectKind.BOT, "LAYER_LIMIT",
                        "层位被止损截断",
                        "逐层实测第 n 层成交后止损价是否已经越过第 n+1 层触发价。不能用止损幅度除以层距来估，因为加仓会让均价下移、止损价跟着移动。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_SURVIVAL, HealthObjectKind.BOT, "MARGIN",
                        "继续逆行多少会爆",
                        "逐层推进模拟：给定继续逆行的幅度，算出已成交层数、新均价与新强平价，二分求出强平价被价格追上的临界位移，再折成概率。",
                        HealthAction.REDUCE_HALF, true, false),
                new HealthRule(DCA_LAYER_FIT, HealthObjectKind.BOT, "LAYER_LIMIT",
                        "层距与本币波动是否匹配",
                        "层距除以 σ₁ₕ：小于 0.5 说明一小时内就会连吃好几层（子弹打光），大于 3 说明层位远到几乎永不成交（策略失效）。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_TP_FIT, HealthObjectKind.BOT, "FILL_ANOMALY",
                        "止盈盖不住成本",
                        "止盈幅度若小于三倍的双边手续费加中位点差，反复成交只会把本金磨掉。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_STATE_STUCK, HealthObjectKind.BOT, "BOT_STATE",
                        "机器人状态卡住",
                        "stopping / pending_signal / no_close_position 停留超过 30 分钟，或 starting 超过 10 分钟：交易所那边多半卡在某个动作上，本地看到的只是最后状态。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_VANISHED, HealthObjectKind.BOT, "BOT_STATE",
                        "本地有、官方列表里没有",
                        "连续缺失满 15 分钟才提示、满 30 分钟才关账：官方接口偶发漏返回是常态，第一次没看到就判死会造成误杀。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_PARAM_DRIFT, HealthObjectKind.BOT, "BOT_STATE",
                        "实际参数与建仓快照不符",
                        "杠杆、层距、加仓倍数或首单金额被改过（人工在 App 上调过），此时所有按快照做的风险计算都失效了。",
                        HealthAction.BLOCK_NEW, true, false),
                new HealthRule(DCA_ORPHAN, HealthObjectKind.BOT, "BOT_STATE",
                        "本地有仓、账本无机器人",
                        "有该币的持仓却没有对应的机器人记录，说明台账漏登或机器人已被外部关闭，剩余仓位处于无人管理的状态。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(DCA_BUDGET, HealthObjectKind.BOT, "CONCENTRATION",
                        "单币预算上限",
                        "该币所有机器人的投入合计占权益的比例上限（A 层 10%、B 层 5%、C 层 2%）。按层给而不是按固定值，因为小币的清算深度根本容不下同样的金额。",
                        HealthAction.BLOCK_NEW, true, false),
                new HealthRule(DCA_FILL_ANOMALY, HealthObjectKind.BOT, "FILL_ANOMALY",
                        "成交价偏离层位",
                        "实际成交价与理论层位价偏差超过 20%。这既是异常检测，也是对「层位等差」这个核心假设的在线检验。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(COIN_EXPOSURE, HealthObjectKind.PORTFOLIO, "CONCENTRATION",
                        "单币总敞口",
                        "同一币上的永续持仓名义额加上该币机器人已成交名义额，与权益比较。用已成交而不是计划上限，否则刚建仓一层就会被算成满仓。",
                        HealthAction.BLOCK_NEW, true, false),
                new HealthRule(CLUSTER_EXPOSURE, HealthObjectKind.PORTFOLIO, "CONCENTRATION",
                        "板块簇集中度",
                        "按静态分簇（主流 / L2 / meme / DeFi 等）合计敞口，超过权益 25% 提示。同簇币在极端行情里相关性接近 1，分散持仓并不等于分散风险。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(ACCOUNT_DRAWDOWN, HealthObjectKind.PORTFOLIO, "CONCENTRATION",
                        "账户回撤",
                        "同账本权益相对 30 天峰值回撤超过 10% 提示、15% 严重。只做风险提示，不阻断下单："
                                + "回撤是已经发生的结果，若据此阻断，账户一旦从历史峰值跌掉 15%，不充值就再也开不了新单。"
                                + "实盘资金可用时用实盘权益快照算峰值，读不到时退回影子账本自己的快照，两本账不混算。",
                        HealthAction.REDUCE_HALF, false, true),
                new HealthRule(MARKET_DATA_FRESH, HealthObjectKind.SYSTEM, "DATA",
                        "行情整体新鲜度",
                        "按每个币自身的更新间隔判断，而不是拿全局最新一根 K 线代表所有币。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(API_ERROR_RATE, HealthObjectKind.SYSTEM, "DATA",
                        "接口错误率",
                        "按端点组拆开看：行情组出错只需提示（数据会延迟），交易组出错才阻断（下单结果不可知）。",
                        HealthAction.NOTIFY, true, false),
                new HealthRule(SHADOW_SCHEDULER, HealthObjectKind.SYSTEM, "DATA",
                        "影子引擎心跳",
                        "影子引擎长时间没有 tick，说明后台线程已停，所有基于影子的判断都失去意义。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(UTILIZATION, HealthObjectKind.SYSTEM, "DATA",
                        "保证金使用率",
                        "使用率过低说明资金闲置、过高说明缓冲不足。这条只提示不阻断：现有口径把全账户保证金与策略权益混算，尚不足以据此拦单。",
                        HealthAction.NOTIFY, false, false),
                new HealthRule(OBJECT_COVERAGE, HealthObjectKind.SYSTEM, "DATA",
                        "检测覆盖完整性",
                        "应检对象与实际产出结论的对象对不上时报警（M2/M3）：漏检在页面上表现为「无事发生」，"
                                + "这比误报危险得多——所以必须由体检自己声明「我少看了几个」。",
                        HealthAction.NOTIFY, false, false));
    }

    /** 按 id 查元数据；未知 id 返回 null（旧数据里的历史规则名会遇到这种情况）。 */
    public static HealthRule find(String id) {
        for (HealthRule rule : all()) {
            if (rule.id().equals(id)) {
                return rule;
            }
        }
        return null;
    }

    /** 该对象类型下的所有规则。 */
    public static List<HealthRule> forKind(String objectKind) {
        return all().stream().filter(r -> r.objectKind().equals(objectKind)).toList();
    }
}
