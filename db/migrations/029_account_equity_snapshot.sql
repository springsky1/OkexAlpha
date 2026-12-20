-- 029: 实盘账户权益快照，账户回撤判据专用。
-- 影子账本的 okx_portfolio_snapshot 记录的是模拟账本（初始 1000 U），不能拿它的峰值去比实盘权益；
-- 两本账分开存放后，实盘回撤只和实盘自己的 30 天峰值比较。
CREATE TABLE IF NOT EXISTS okx_account_equity_snapshot (
    ts_ms          bigint PRIMARY KEY,
    equity_usd     double precision NOT NULL,
    available_usd  double precision,
    position_count integer,
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_account_equity_snapshot_ts ON okx_account_equity_snapshot (ts_ms DESC);
COMMENT ON TABLE okx_account_equity_snapshot IS '实盘账户权益快照：健康度账户回撤判据的 30 天峰值来源';
