-- 022: 运行中订单的权益曲线（每个运行项每分钟一行）
--
-- 为什么单独一张表：订单页的「运行中」把三类东西并成一张卡片列表——交易所实时持仓（PERP）、
-- 官方合约马丁机器人（MARTINGALE）、影子策略（SHADOW）。三类数据源都不保存历史权益，
-- 而「这条曲线是不是在缩水」只能靠我们自己的采样累积出来。
--
-- 主键口径：(item_kind, item_key, ts_ms)。同一采样轮重复写同一毫秒直接 DO NOTHING——
-- 采样是纯追加的观测，不做覆盖，避免把上一轮的真实观测改成这一轮的读数。
-- item_kind 取 PERP / MARTINGALE / SHADOW（与接口返回小写 kind 一一对应，库里存大写便于人工 readonly 查）。
-- 金额列一律 double precision，时间列一律 bigint 毫秒（与账户域其它表的约定一致）。

CREATE TABLE IF NOT EXISTS okx_running_equity (
    id                 bigserial PRIMARY KEY,
    item_kind          text NOT NULL,
    item_key           text NOT NULL,
    ts_ms              bigint NOT NULL,
    equity_usd         double precision,
    invested_usd       double precision,
    realized_pnl_usd   double precision,
    unrealized_pnl_usd double precision,
    total_pnl_usd      double precision,
    return_pct         double precision,
    detail             jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (item_kind, item_key, ts_ms)
);

CREATE INDEX IF NOT EXISTS idx_okx_running_equity_item
    ON okx_running_equity (item_kind, item_key, ts_ms DESC);

COMMENT ON TABLE okx_running_equity IS
    '运行中订单权益曲线：每个运行项（持仓/马丁/影子策略）每分钟一行，由 RunningEquitySampler 追加，只写不改';
COMMENT ON COLUMN okx_running_equity.item_kind IS
    'PERP = 交易所实时持仓；MARTINGALE = 官方合约马丁机器人；SHADOW = 本地影子策略';
COMMENT ON COLUMN okx_running_equity.item_key IS
    'PERP = instId|posSide；MARTINGALE = algoId；SHADOW = strategy-<id>（与接口 key 字段完全一致）';
COMMENT ON COLUMN okx_running_equity.equity_usd IS
    '权益 = invested_usd + total_pnl_usd；任一为 null 时本列也是 null（不猜）';
COMMENT ON COLUMN okx_running_equity.detail IS
    '预留明细位：当前采样不写内容，恒为默认空对象 {}'