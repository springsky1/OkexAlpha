-- 027: 影子单账户账本 v2（交易回合 / 动作订单 / 资金流水 / 权益快照）
-- 幂等：新库由 schema.sql 建表后本迁移只做回填；旧库在这里补列、回填并建唯一索引。

CREATE TABLE IF NOT EXISTS okx_shadow_account (
    id                  smallint PRIMARY KEY,
    epoch               bigint NOT NULL DEFAULT 0,
    initial_capital_usd double precision NOT NULL DEFAULT 1000,
    cash_usd            double precision NOT NULL DEFAULT 1000,
    realized_pnl_usd    double precision NOT NULL DEFAULT 0,
    fees_usd            double precision NOT NULL DEFAULT 0,
    funding_usd         double precision NOT NULL DEFAULT 0,
    started_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS okx_shadow_cash_ledger (
    id                bigserial PRIMARY KEY,
    ts_ms             bigint NOT NULL,
    entry_type        text NOT NULL,
    amount_usd        double precision NOT NULL,
    balance_after_usd double precision NOT NULL,
    trade_id          bigint,
    order_id          bigint,
    note              text,
    created_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_shadow_cash_type CHECK (entry_type IN ('INITIAL','MARGIN_LOCK','MARGIN_RELEASE','FEE','FUNDING','REALIZED_PNL'))
);
CREATE INDEX IF NOT EXISTS idx_okx_shadow_cash_time ON okx_shadow_cash_ledger (ts_ms DESC, id DESC);

ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS owner_key text;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS exit_px double precision;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS realized_pnl_usd double precision;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS gross_pnl_usd double precision;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS fee_usd double precision;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS funding_usd double precision;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS close_reason text;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS layers_count integer;
ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS reentry_blocked_until timestamptz;

ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS trade_id bigint;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS action text;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS source text;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS fee_usd double precision;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS funding_usd double precision;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS gross_pnl_usd double precision;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS realized_pnl_usd double precision;
ALTER TABLE okx_shadow_order ADD COLUMN IF NOT EXISTS client_order_id text;

ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS initial_capital_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS cash_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS margin_used_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS realized_pnl_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS fees_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS funding_usd double precision;
ALTER TABLE okx_portfolio_snapshot ADD COLUMN IF NOT EXISTS open_entry_fee_usd double precision;

-- 旧数据回填：先补 owner_key
UPDATE okx_shadow_position
SET owner_key = CASE WHEN strategy_id IS NULL THEN 'manual' ELSE 'strategy:' || strategy_id END
WHERE owner_key IS NULL;

-- 旧 CLOSED 行：旧 unrealized_pnl 实际是平仓已实现盈亏
UPDATE okx_shadow_position
SET realized_pnl_usd = COALESCE(unrealized_pnl, 0),
    gross_pnl_usd = COALESCE(unrealized_pnl, 0),
    exit_px = COALESCE(exit_px, mark_px),
    close_reason = COALESCE(close_reason, 'LEGACY'),
    fee_usd = COALESCE(fee_usd, 0),
    funding_usd = COALESCE(funding_usd, 0),
    unrealized_pnl = 0
WHERE status = 'CLOSED' AND close_reason IS NULL;

UPDATE okx_shadow_position
SET layers_count = 1
WHERE status = 'OPEN' AND layers_count IS NULL;

-- 为唯一部分索引清理历史重复 OPEN：每个 (owner_key, inst_id) 只保留最早一笔
WITH ranked AS (
    SELECT id, row_number() OVER (PARTITION BY owner_key, inst_id ORDER BY id) AS rn
    FROM okx_shadow_position WHERE status = 'OPEN'
)
UPDATE okx_shadow_position p
SET status = 'CLOSED', close_reason = 'LEGACY_DUPLICATE', unrealized_pnl = 0,
    realized_pnl_usd = 0, gross_pnl_usd = 0, fee_usd = 0, funding_usd = 0,
    exit_px = COALESCE(exit_px, mark_px), closed_at = COALESCE(closed_at, now()), updated_at = now()
FROM ranked r WHERE p.id = r.id AND r.rn > 1;

-- 同参策略样本：每个 (inst_id, side, param_fingerprint) 只保留最早一笔
WITH ranked AS (
    SELECT id, row_number() OVER (PARTITION BY inst_id, side, param_fingerprint ORDER BY id) AS rn
    FROM okx_shadow_position
    WHERE status = 'OPEN' AND strategy_id IS NOT NULL AND param_fingerprint IS NOT NULL
)
UPDATE okx_shadow_position p
SET status = 'CLOSED', close_reason = 'LEGACY_DUPLICATE', unrealized_pnl = 0,
    realized_pnl_usd = 0, gross_pnl_usd = 0, fee_usd = 0, funding_usd = 0,
    exit_px = COALESCE(exit_px, mark_px), closed_at = COALESCE(closed_at, now()), updated_at = now()
FROM ranked r WHERE p.id = r.id AND r.rn > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_shadow_pos_open_owner
    ON okx_shadow_position (owner_key, inst_id) WHERE status = 'OPEN';
CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_shadow_pos_open_sample
    ON okx_shadow_position (inst_id, side, param_fingerprint)
    WHERE status = 'OPEN' AND strategy_id IS NOT NULL AND param_fingerprint IS NOT NULL;

UPDATE okx_shadow_order
SET source = CASE WHEN reason LIKE 'LIVE_ORDER%' THEN 'LIVE_AUDIT' ELSE 'SHADOW' END
WHERE source IS NULL;

UPDATE okx_shadow_order
SET action = CASE
    WHEN reason LIKE 'LIVE_ORDER%' THEN 'LIVE_ORDER'
    WHEN reason IN ('OPEN', 'COPY_OPEN') THEN 'OPEN'
    WHEN reason = 'LAYER' THEN 'ADD'
    WHEN reason IN ('TP', 'SL', 'LIQUIDATION', 'TIMEOUT', 'MANUAL_CLOSE', 'CLOSE_ALL') THEN 'CLOSE'
    ELSE 'OTHER' END
WHERE action IS NULL;

UPDATE okx_shadow_order SET fee_usd = 0 WHERE fee_usd IS NULL AND source = 'SHADOW';
UPDATE okx_shadow_order SET funding_usd = 0 WHERE funding_usd IS NULL AND source = 'SHADOW';
UPDATE okx_shadow_order SET gross_pnl_usd = 0, realized_pnl_usd = 0
WHERE (gross_pnl_usd IS NULL OR realized_pnl_usd IS NULL) AND source = 'SHADOW';

CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_shadow_order_client
    ON okx_shadow_order (client_order_id) WHERE client_order_id IS NOT NULL;

-- 初始账户：初始资金 1000U，已用保证金从现金扣除，旧已实现盈亏与费用并入累计口径
INSERT INTO okx_shadow_account (id, epoch, initial_capital_usd, cash_usd, realized_pnl_usd, fees_usd, funding_usd, started_at, updated_at)
SELECT 1, 0, 1000,
       1000 - COALESCE((SELECT sum(margin_usd) FROM okx_shadow_position WHERE status = 'OPEN'), 0),
       COALESCE((SELECT sum(realized_pnl_usd) FROM okx_shadow_position WHERE status = 'CLOSED'), 0),
       COALESCE((SELECT sum(fee_usd) FROM okx_shadow_position WHERE status = 'CLOSED'), 0),
       COALESCE((SELECT sum(funding_usd) FROM okx_shadow_position WHERE status = 'CLOSED'), 0),
       now(), now()
ON CONFLICT (id) DO NOTHING;
