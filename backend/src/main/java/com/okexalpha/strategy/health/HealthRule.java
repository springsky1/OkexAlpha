package com.okexalpha.strategy.health;

/**
 * 一条健康度规则的元数据。
 *
 * <p>规则名、级别、是否阻断、默认动作全部集中在 {@link HealthRules} 里声明，
 * 前端从端点读取，而不是自己再抄一份硬编码列表——过去的实现里前端写死九个规则名，
 * 后端一改名字，页面上就出现一堆找不到对应关系的历史记录。</p>
 *
 * @param id          稳定标识，落库与前端都用它，改名等于换规则
 * @param objectKind  这条规则检查的对象类型（{@link HealthObjectKind}）
 * @param tag         风险维度标签，用于在页面上分组而不合成总分
 * @param title       人话标题
 * @param description 这条规则到底在防什么，以及为什么阈值是这么定的
 * @param defaultAction 命中 CRITICAL 时的建议动作
 * @param blocking    是否参与交易门禁（只有 true 且级别 CRITICAL 才阻断）
 * @param immediate   是否绕过「持续性确认」直接判定（仅用于逻辑矛盾类风险）
 */
public record HealthRule(String id, String objectKind, String tag, String title, String description,
        String defaultAction, boolean blocking, boolean immediate) {

    public HealthRule {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("rule id must not be blank");
        }
        if (defaultAction == null) {
            defaultAction = HealthAction.NOTIFY;
        }
    }
}

