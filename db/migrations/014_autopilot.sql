-- 014_autopilot：每日/每 N 日自动回测寻优 → 自动提升 → 自动开影子/真实订单
--
-- 两张表：
--   * okx_autopilot_config：单行配置（id 恒为 1），页面开关写这里，重启后保持；
--   * okx_autopilot_run   ：每次自动/手动触发一条执行记录（含跳过与失败原因）。
--
-- 到期判定不落库：nextDueAt = 上一条 DONE/FAILED 记录的本地日期 + interval_days 天 @ run_at
-- （Asia/Shanghai），SKIPPED 不推进排期，避免"回测在跑被跳过 → 排期白等一天"。
-- 幂等：同一时刻只允许一条 RUNNING（repository.hasRunningRun + 进程内 CAS）。

CREATE TABLE IF NOT EXISTS okx_autopilot_config (
    id               smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    enabled          boolean  NOT NULL DEFAULT false,
    interval_days    integer  NOT NULL DEFAULT 1,
    run_at           text     NOT NULL DEFAULT '09:30',
    bar              text     NOT NULL DEFAULT '1m',
    coin_limit       integer  NOT NULL DEFAULT 12,
    combos           integer  NOT NULL DEFAULT 400,
    auto_promote     boolean  NOT NULL DEFAULT true,
    auto_shadow      boolean  NOT NULL DEFAULT true,
    auto_real        boolean  NOT NULL DEFAULT false,
    max_real_orders  integer  NOT NULL DEFAULT 3,
    updated_by       text,
    updated_at       timestamptz NOT NULL DEFAULT now()
);

-- 默认行：关闭状态，等页面显式打开（不改变现有生产行为）
INSERT INTO okx_autopilot_config (id) VALUES (1) ON CONFLICT (id) DO NOTHING;

CREATE TABLE IF NOT EXISTS okx_autopilot_run (
    id              bigserial PRIMARY KEY,
    trigger         text NOT NULL CHECK (trigger IN ('SCHEDULE', 'MANUAL')),
    status          text NOT NULL CHECK (status IN ('RUNNING', 'DONE', 'FAILED', 'SKIPPED')),
    backtest_run_id bigint,
    strategy_id     bigint,
    shadow_opened   integer NOT NULL DEFAULT 0,
    real_opened     integer NOT NULL DEFAULT 0,
    detail          jsonb,
    note            text,
    error           text,
    started_at      timestamptz NOT NULL DEFAULT now(),
    finished_at     timestamptz
);

CREATE INDEX IF NOT EXISTS idx_okx_autopilot_run_started ON okx_autopilot_run (started_at DESC);
