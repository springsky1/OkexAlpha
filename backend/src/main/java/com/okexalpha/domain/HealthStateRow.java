package com.okexalpha.domain;

import java.time.OffsetDateTime;

/**
 * 健康度跨轮状态（okx_health_state 一行）：一个 (对象, 规则) 的历史。
 *
 * <p>为什么必须落库而不是只放内存：体检会随进程重启、部署重启、容器被踢而重建。
 * 如果「连续 3 轮才升级」的计数只存在内存里，每次重启都会把已经持续三天的强平风险重新算成第一轮，
 * 它于是永远升不到 CRITICAL——防误杀最后会退化成「什么都发现不了」。</p>
 *
 * @param objectKind        对象类型：COIN / BOT / PORTFOLIO / SYSTEM
 * @param objectId          对象 id：币是 instId，机器人是 algoId
 * @param rule              规则 id
 * @param level             当前生效级别（已过持续性确认与 pin）
 * @param prevLevel         上一轮生效级别，用于迟滞与「刚刚恶化」提示
 * @param confirmationCount 连续命中轮数（升级计数）
 * @param releaseCount      连续回落的轮数（降级计数）；与升级计数分开，否则两者会互相清零
 * @param lastSeenAt        该规则最后一次被评估到的时刻（对象清单自检用）
 * @param pinnedUntil       人工 pin 到期时刻；过期自动失效，防止 pin 被遗忘成永久静音
 * @param pinnedBy          pin 的操作者
 * @param suppressedLevel   被抑制的目标级别（如流动性恶化期间抑制 autoExit），只影响处置不影响判定
 * @param metricJson        最近一次证据
 * @param updatedAt         本行更新时间
 */
public record HealthStateRow(
        String objectKind,
        String objectId,
        String rule,
        String level,
        String prevLevel,
        int confirmationCount,
        int releaseCount,
        OffsetDateTime lastSeenAt,
        OffsetDateTime pinnedUntil,
        String pinnedBy,
        String suppressedLevel,
        String metricJson,
        OffsetDateTime updatedAt) {

    /** 人工 pin 在 {@code nowMs} 时刻是否仍然有效。 */
    public boolean pinned(long nowMs) {
        return pinnedUntil != null && pinnedUntil.toInstant().toEpochMilli() > nowMs;
    }
}
