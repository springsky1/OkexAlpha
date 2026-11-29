package com.okexalpha.strategy.health;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.okexalpha.domain.HealthStateRow;

/**
 * 仲裁器：把「规则算出来的原始结论」变成「这一轮真正生效的结论」。
 *
 * <p>它是整个健康度里唯一有记忆的一层，也是防误杀的核心。规则层是纯函数——同样的输入永远给同样的
 * 输出；仲裁器则回答另一个问题：<b>这个结论持续了多久、上次是什么、人有没有说过先别管</b>。</p>
 *
 * <p>四道闸在这一个类里落地：</p>
 * <ul>
 *   <li><b>G3 持续性确认</b>：首次命中最多 WATCH，连续 3 轮才到 WARN，连续 6 轮才允许 CRITICAL。
 *       单轮抖动永远不可能触发平仓。</li>
 *   <li><b>G4 迟滞</b>：升级立刻按阶梯，降级要连续 {@link #RELEASE_ROUNDS} 轮确认。
 *       没有这一条，风险在阈值附近来回时会每分钟闪一次告警。</li>
 *   <li><b>G5 人工 pin</b>：带过期时间的静音，到期自动恢复，不会变成永久失聪。</li>
 *   <li><b>G6 多维度</b>：CRITICAL 需要至少两个彼此独立的维度同时有问题。
 *       单条规则独自把结论推到 CRITICAL 只保留 WARN——除非它是逻辑矛盾类（immediate）。</li>
 * </ul>
 *
 * <p>例外通道：{@link HealthRule#immediate()} 为真的规则（止损在强平之后、止损层位一次都轮不到、
 * 本地有但官方已经没有）不走任何确认与迟滞。它们描述的是<b>已经存在的逻辑矛盾</b>，不是「可能发生的风险」，
 * 多等三轮不会让它变真或变假，只会让错误多存在三轮。</p>
 */
public final class HealthArbiter {

    /** 连续命中多少轮才允许升到 WARN。 */
    public static final int CONFIRM_TO_WARN = 3;

    /** 连续命中多少轮才允许升到 CRITICAL。 */
    public static final int CONFIRM_TO_CRITICAL = 6;

    /** 连续多少轮「已回落」才真正降级。 */
    public static final int RELEASE_ROUNDS = 2;

    /** 人工 pin 的默认时长（毫秒）。 */
    public static final long PIN_DEFAULT_MS = 24L * 3_600_000L;

    private HealthArbiter() {
    }

    /**
     * 单条规则的仲裁结果。
     *
     * @param state   要写回状态表的新行
     * @param level   本轮真正生效的级别
     * @param changed 级别是否相对上一轮发生了变化（用于决定要不要发通知）
     */
    public record Decision(HealthStateRow state, String level, boolean changed) {

        public boolean blocking() {
            return HealthLevel.blocksTrading(level);
        }
    }

    /**
     * 仲裁一条规则的一轮结果。
     *
     * @param prev 上一轮状态；首次出现传 null
     * @param raw  规则层给出的结论
     * @param nowMs 当前时刻
     */
    public static Decision decide(HealthStateRow prev, RuleResult raw, long nowMs) {
        String rawLevel = raw.level();
        HealthRule meta = HealthRules.find(raw.ruleId());
        boolean immediate = meta != null && meta.immediate();

        int prevConfirm = prev == null ? 0 : prev.confirmationCount();
        int prevRelease = prev == null ? 0 : prev.releaseCount();
        String prevLevel = prev == null || !HealthLevel.known(prev.level()) ? HealthLevel.OK : prev.level();

        boolean hit = HealthLevel.severity(rawLevel) >= HealthLevel.severity(HealthLevel.WATCH);

        int confirm;
        int release;
        String effective;

        if (immediate) {
            // 例外通道：逻辑矛盾不需要确认，也不需要迟滞——它现在是错的，现在就报。
            confirm = hit ? prevConfirm + 1 : 0;
            release = 0;
            effective = rawLevel;
        } else if (hit) {
            confirm = prevConfirm + 1;
            release = 0;
            effective = HealthLevel.cap(rawLevel, allowedByConfirmation(confirm));
        } else {
            confirm = 0;
            release = prevRelease + 1;
            // 迟滞：要真正降下来，得连续若干轮都确认已经回落。
            effective = HealthLevel.severity(prevLevel) > HealthLevel.severity(rawLevel) && release < RELEASE_ROUNDS
                    ? prevLevel
                    : rawLevel;
        }

        // 人工 pin：有效期内最多到 WATCH。pin 不是删除，级别与证据照常记录，只是不许它去动交易。
        if (prev != null && prev.pinned(nowMs)) {
            effective = HealthLevel.cap(effective, HealthLevel.WATCH);
        }

        HealthStateRow next = new HealthStateRow(
                raw.objectKind(), raw.objectId(), raw.ruleId(), effective, prevLevel, confirm, release,
                prev == null ? null : prev.lastSeenAt(),
                prev == null ? null : prev.pinnedUntil(),
                prev == null ? null : prev.pinnedBy(),
                prev == null ? null : prev.suppressedLevel(),
                null, null);
        boolean changed = !effective.equals(prevLevel);
        return new Decision(next, effective, changed);
    }

    /** 确认轮数到哪一步就允许到哪一级。首轮与次轮封顶 WATCH——这是防误杀最关键的一道。 */
    public static String allowedByConfirmation(int confirm) {
        if (confirm >= CONFIRM_TO_CRITICAL) {
            return HealthLevel.CRITICAL;
        }
        if (confirm >= CONFIRM_TO_WARN) {
            return HealthLevel.WARN;
        }
        return HealthLevel.WATCH;
    }

    /**
     * G6 多维度闸：同一对象上，CRITICAL 需要至少两个不同维度同时出问题。
     *
     * <p>理由来自实盘：单条规则误判（例如某次盘口采样恰好稀薄）把结论推到 CRITICAL 就去平仓，
     * 代价远大于晚一轮发现。两个互不相关的维度同时报，几乎不可能是同一个数据故障造成的。</p>
     *
     * <p>immediate 规则不受此闸约束——它们本身就是逻辑矛盾，不是「风险信号」。</p>
     */
    public static List<RuleResult> applyDimensionGate(List<RuleResult> results) {
        Set<String> dimensions = new LinkedHashSet<>();
        for (RuleResult r : results) {
            if (HealthLevel.severity(r.level()) >= HealthLevel.severity(HealthLevel.WARN)) {
                HealthRule meta = HealthRules.find(r.ruleId());
                dimensions.add(meta == null ? r.ruleId() : meta.tag());
            }
        }
        if (dimensions.size() >= 2) {
            return results;
        }
        List<RuleResult> out = new ArrayList<>(results.size());
        for (RuleResult r : results) {
            HealthRule meta = HealthRules.find(r.ruleId());
            boolean immediate = meta != null && meta.immediate();
            if (!immediate && HealthLevel.CRITICAL.equals(r.level())) {
                out.add(downgrade(r, HealthLevel.WARN, "单维度 CRITICAL 降级：需要两个独立维度同时报"));
            } else {
                out.add(r);
            }
        }
        return out;
    }

    /** 把一个结果降级并重算 blocking（level 变了 blocking 必须跟着变，否则会出现「WARN 却拦单」）。 */
    static RuleResult downgrade(RuleResult r, String level, String note) {
        String capped = DataQuality.capLevel(level, r.quality());
        Map<String, Object> metric = new java.util.LinkedHashMap<>(r.metric());
        metric.put("downgradeGate", note);
        metric.put("originalLevel", r.level());
        return RuleResult.of(r.ruleId(), r.objectKind(), r.objectId(), capped, r.quality(), r.kValue(), r.pValue(),
                r.message() + "（" + note + "）", metric);
    }

    /** 该对象本轮是否应该阻断新开仓。只有 CRITICAL 且 blocking 才算。 */
    public static boolean blocks(List<RuleResult> results) {
        for (RuleResult r : results) {
            if (r.blocking() && HealthLevel.blocksTrading(r.level())) {
                return true;
            }
        }
        return false;
    }

    /** 对象级汇总级别：取所有规则里最严重的那个，UNKNOWN 不压过真实风险。 */
    public static String aggregateLevel(List<RuleResult> results) {
        String worst = HealthLevel.OK;
        for (RuleResult r : results) {
            worst = HealthLevel.max(worst, r.level());
        }
        return worst;
    }
}
