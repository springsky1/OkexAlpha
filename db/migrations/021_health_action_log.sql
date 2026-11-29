-- 021: 健康度处置动作流水（G4 动作后冷却的依据）
--
-- 为什么单独一张表：okx_health_verdict 记「判了什么」，本表记「真的动了什么手」。
-- 两者不一一对应——auto-exit 关闭时只会有结论没有动作，而冷却只关心动作何时发生。
-- 冷却查询的形状是 (object_kind, object_id, rule) + acted_at DESC，所以索引按这个顺序建。

CREATE TABLE IF NOT EXISTS okx_health_action_log (
    id           bigserial   PRIMARY KEY,
    acted_at     timestamptz NOT NULL DEFAULT now(),
    object_kind  text        NOT NULL,
    object_id    text        NOT NULL,
    rule         text        NOT NULL,
    action       text        NOT NULL,
    reason       text,
    metric       jsonb       NOT NULL DEFAULT '{}'::jsonb,
    operator     text
);

CREATE INDEX IF NOT EXISTS idx_okx_health_action_object
    ON okx_health_action_log (object_kind, object_id, acted_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_action_rule
    ON okx_health_action_log (rule, acted_at DESC);

COMMENT ON TABLE okx_health_action_log IS
    '健康度处置动作流水：动作后冷却（G4）与「这个仓位被自动平过几次」的唯一依据';
COMMENT ON COLUMN okx_health_action_log.action IS
    'NOTIFY / BLOCK_NEW / REDUCE_HALF / CLOSE_ALL，取值来自 HealthAction';
COMMENT ON COLUMN okx_health_action_log.operator IS
    'SYSTEM = 体检自动执行；其它值为人工操作的标识';