package com.okexalpha.web.dto;

/**
 * 自动寻优配置更新请求（全部可选：null = 保持当前值）。
 *
 * @param enabled       总开关（打开后按 interval_days / run_at 到期自动执行）
 * @param intervalDays  间隔天数 1~30
 * @param runAt         每日触发时刻 HH:mm（Asia/Shanghai）
 * @param bar           回测 K 线周期
 * @param coinLimit     回测币数 1~50
 * @param combos        抽样参数组合数 1~20000
 * @param autoPromote   是否把 CANDIDATE 冠军自动提升为策略
 * @param autoShadow    是否在提升后立即跑一次影子 tick
 * @param autoReal      是否下真实单（要求已切 REAL 且 trading.enabled=true）
 * @param maxRealOrders 单次最多真实下单笔数 1~10
 * @param actor         操作人（审计列）
 */
public record AutopilotConfigRequest(Boolean enabled, Integer intervalDays, String runAt, String bar,
        Integer coinLimit, Integer combos, Boolean autoPromote, Boolean autoShadow, Boolean autoReal,
        Integer maxRealOrders, String actor) {
}
