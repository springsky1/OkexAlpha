package com.okexalpha.domain;

import java.time.OffsetDateTime;

/**
 * 一条健康度判定流水（okx_health_verdict 一行）。
 *
 * <p>这张表存在的理由是「让告警可以被审判」：每条结论都记下当时用的画像版本、归一化距离 k、
 * 折算概率 p 与最终动作，并在 1h / 4h / 24h 后回填「风险到底发生了没有」。
 * 没有这张表，阈值只能靠感觉调；有了它，误报率是可以被数出来的。</p>
 *
 * @param id              自增主键
 * @param checkedAt       判定时刻
 * @param objectKind      对象类型
 * @param objectId        对象 id
 * @param rule            规则 id
 * @param level           最终生效级别（已过状态机）
 * @param blocking        是否允许用于阻断交易
 * @param kValue          归一化距离（几倍 sigma）；不适用为 NaN
 * @param pValue          H 小时窗口内击穿概率；不适用为 NaN
 * @param profileVersion  判定时该币画像版本
 * @param botParamsVersion 判定时该机器人的参数快照版本
 * @param dataQuality     数据可信度
 * @param message         一句话说明
 * @param metricJson      证据明细
 * @param actionTaken     实际执行的动作；未执行为 null
 * @param outcome1h       1 小时后的实际结果（HIT / MISS / UNKNOWN）
 * @param outcome4h       4 小时后
 * @param outcome24h      24 小时后；非空表示该行已完成回填
 * @param outcomeCheckedAt 最近一次回填时刻
 */
public record HealthVerdictRow(
        long id,
        OffsetDateTime checkedAt,
        String objectKind,
        String objectId,
        String rule,
        String level,
        boolean blocking,
        Double kValue,
        Double pValue,
        Integer profileVersion,
        Integer botParamsVersion,
        String dataQuality,
        String message,
        String metricJson,
        String actionTaken,
        String outcome1h,
        String outcome4h,
        String outcome24h,
        OffsetDateTime outcomeCheckedAt) {
}

