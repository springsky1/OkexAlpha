package com.okexalpha.web.dto;

import com.okexalpha.strategy.engine.ParamRanges;

/**
 * 自动寻优配置更新请求（全部可选：null = 保持当前值）。
 *
 * @param enabled       总开关（打开后按 interval_days / run_at 到期自动执行）
 * @param intervalDays  间隔天数 1~30
 * @param runAt         每日触发时刻 HH:mm（Asia/Shanghai）
 * @param bar           回测 K 线周期
 * @param coinLimit     回测币数 1~600（600 = 覆盖库内全部 live SWAP）
 * @param combos        抽样参数组合数 1~100000（实际不会超过展开后的网格组数）
 * @param autoPromote   是否把 CANDIDATE 冠军自动提升为策略
 * @param autoShadow    是否在提升后立即跑一次影子 tick
 * @param autoReal      是否下真实单（要求已切 REAL 且 trading.enabled=true）
 * @param maxRealOrders 单次最多真实下单笔数 1~500（金额受日名义额上限与已有持仓约束）
 * @param preset        参数范围预设：default / conservative / balanced / aggressive / okx_dca / all
 *                      （all = 逐一遍历，取第一个出 CANDIDATE 的批次）
 * @param actor         操作人（审计列）
 * @param orderType     开单类型 NONE / SHADOW / REAL / BOTH（给了就以它为准，覆盖 autoShadow / autoReal）
 * @param paramRanges   自定义四维参数范围（杠杆/最大层数/层间距/金额倍率）；null = 保持当前，四维全空 = 回落预设内置
 */
public record AutopilotConfigRequest(Boolean enabled, Integer intervalDays, String runAt, String bar,
        Integer coinLimit, Integer combos, Boolean autoPromote, Boolean autoShadow, Boolean autoReal,
        Integer maxRealOrders, String preset, String actor, String orderType, ParamRanges paramRanges) {
}
