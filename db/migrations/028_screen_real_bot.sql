-- 028: 选币筛选 → 真实 OKX contract_dca 马丁机器人开单记录
-- 幂等：可重复执行；成功/失败/占位都落本表，不修改 okx_entry_signal 结构。

CREATE TABLE IF NOT EXISTS okx_screen_real_bot (
    id                bigserial PRIMARY KEY,
    signal_id         bigint NOT NULL REFERENCES okx_entry_signal(id),
    snapshot_id       bigint,
    inst_id           text NOT NULL,
    side              text NOT NULL,
    status            text NOT NULL,
    algo_id           text,
    strategy_id       bigint,
    init_ord_amt      double precision,
    safety_ord_amt    double precision,
    investment_usd    double precision,
    notional_usd      double precision,
    params_json       jsonb,
    body_json         jsonb,
    gate_json         jsonb,
    error             text,
    created_at_ms     bigint NOT NULL,
    updated_at_ms     bigint NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_screen_real_bot_status CHECK (status IN ('CLAIMED', 'CREATED', 'FAILED')),
    CONSTRAINT ck_okx_screen_real_bot_side CHECK (side IN ('LONG', 'SHORT'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_screen_real_bot_signal_active
    ON okx_screen_real_bot (signal_id) WHERE status IN ('CLAIMED', 'CREATED');
CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_screen_real_bot_inst_claim
    ON okx_screen_real_bot (inst_id) WHERE status = 'CLAIMED';
CREATE INDEX IF NOT EXISTS idx_okx_screen_real_bot_inst_created
    ON okx_screen_real_bot (inst_id, created_at_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_screen_real_bot_status_created
    ON okx_screen_real_bot (status, created_at_ms);

COMMENT ON TABLE okx_screen_real_bot IS
    '选币筛选信号触发的真实马丁机器人开单尝试：CLAIMED 占位中 / CREATED 已创建 / FAILED 失败（信号保持 PENDING 可重试）';
