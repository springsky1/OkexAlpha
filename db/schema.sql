-- =====================================================================
-- OkexAlpha 数据库结构（PostgreSQL 18）
-- 幂等：全部 IF NOT EXISTS，可重复执行
-- 约定：时间列统一 epoch 毫秒 bigint（*_ms）
-- 数值：K线/资金费率等长时序表用 double precision（8 字节，压缩率高），
--       品种/币种等小表仍用 numeric（无损，行数少无所谓）
-- 时序增强（TimescaleDB）由 db/migrations/*.sql 在启动时增量应用，
-- 见 docs/STORAGE.md；本文件只负责"建出干净的基础表"。
-- =====================================================================

-- 1. 交易品种（含 SPOT/SWAP/FUTURES/OPTION/MARGIN）
CREATE TABLE IF NOT EXISTS okx_instrument (
    inst_id       text PRIMARY KEY,
    inst_type     text NOT NULL,
    inst_family   text,
    uly           text,
    base_ccy      text,
    quote_ccy     text,
    settle_ccy    text,
    ct_type       text,
    ct_val        numeric,
    ct_val_ccy    text,
    ct_mult       numeric,
    lever         numeric,
    tick_sz       numeric,
    lot_sz        numeric,
    min_sz        numeric,
    list_time_ms  bigint,
    exp_time_ms   bigint,
    state         text,
    rule_type     text,
    category      text,
    inst_category text,
    option_type   text,
    alias         text,
    raw           jsonb,
    last_seen_at  timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_instrument_type        ON okx_instrument (inst_type);
CREATE INDEX IF NOT EXISTS idx_okx_instrument_family      ON okx_instrument (inst_family);
CREATE INDEX IF NOT EXISTS idx_okx_instrument_base_ccy    ON okx_instrument (base_ccy);
CREATE INDEX IF NOT EXISTS idx_okx_instrument_state       ON okx_instrument (state);

-- 2. 平台支持的币种（由 okx_instrument 派生）
CREATE TABLE IF NOT EXISTS okx_coin (
    coin                  text PRIMARY KEY,
    channels              text[],
    roles                 text[],
    quote_ccys            text[],
    inst_count            integer NOT NULL DEFAULT 0,
    spot_inst_count       integer NOT NULL DEFAULT 0,
    swap_inst_count       integer NOT NULL DEFAULT 0,
    futures_inst_count    integer NOT NULL DEFAULT 0,
    option_inst_count     integer NOT NULL DEFAULT 0,
    margin_inst_count     integer NOT NULL DEFAULT 0,
    updated_at            timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_coin_channels ON okx_coin USING gin (channels);

-- 3. K 线：kline_type = CANDLE | MARK（只补拉永续合约 SWAP，指数 K 线已下线）
-- double precision：价格列为 float8，比 numeric 每列省 varlena 头，且能走列式压缩
-- confirm boolean：true=已收敛（OKX 1），false=当前未收盘 bar
CREATE TABLE IF NOT EXISTS okx_kline (
    kline_type    text NOT NULL,
    inst_id       text NOT NULL,
    bar           text NOT NULL,
    ts_ms         bigint NOT NULL,
    inst_type     text,
    open          double precision,
    high          double precision,
    low           double precision,
    close         double precision,
    vol           double precision,
    vol_ccy       double precision,
    vol_ccy_quote double precision,
    confirm       boolean NOT NULL DEFAULT false,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_kline PRIMARY KEY (kline_type, inst_id, bar, ts_ms),
    CONSTRAINT ck_okx_kline_type CHECK (kline_type IN ('CANDLE', 'MARK'))
);
-- 主键已按 (kline_type, inst_id, bar, ts_ms) 排序，等值前缀 + 时间范围可直接用 PK 索引；
-- 额外 lookup 索引用于"先按 inst_id/bar 过滤再取最近 N 根"的倒序扫描。
CREATE INDEX IF NOT EXISTS idx_okx_kline_lookup ON okx_kline (inst_id, bar, kline_type, ts_ms DESC);

-- 4. 资金费率（当前快照 + 历史）
CREATE TABLE IF NOT EXISTS okx_funding_rate (
    inst_id              text NOT NULL,
    funding_time_ms      bigint NOT NULL,
    inst_type            text,
    funding_rate         double precision NOT NULL,
    realized_rate        double precision,
    method               text,
    formula_type         text,
    settled              boolean NOT NULL DEFAULT false,
    premium              double precision,
    interest_rate        double precision,
    next_funding_time_ms bigint,
    impact_value         double precision,
    min_funding_rate     double precision,
    max_funding_rate     double precision,
    ts_ms                bigint,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_funding_rate PRIMARY KEY (inst_id, funding_time_ms)
);
CREATE INDEX IF NOT EXISTS idx_okx_funding_rate_time ON okx_funding_rate (inst_id, funding_time_ms DESC);

-- 5. 多空比 / 精英持仓（ratio_type 见 domain.RatioType）
CREATE TABLE IF NOT EXISTS okx_long_short_ratio (
    ratio_type       text NOT NULL,
    scope            text NOT NULL,
    period           text NOT NULL,
    ts_ms            bigint NOT NULL,
    scope_kind       text NOT NULL,
    long_short_ratio numeric NOT NULL,
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_long_short_ratio PRIMARY KEY (ratio_type, scope, period, ts_ms),
    CONSTRAINT ck_okx_lsr_scope_kind CHECK (scope_kind IN ('CCY', 'INST')),
    CONSTRAINT ck_okx_lsr_ratio_type CHECK (ratio_type IN (
        'LSR_ACCOUNT_CCY', 'LSR_ACCOUNT_CONTRACT', 'TOP_TRADER_ACCOUNT', 'TOP_TRADER_POSITION'))
);
CREATE INDEX IF NOT EXISTS idx_okx_lsr_lookup ON okx_long_short_ratio (scope, period, ratio_type, ts_ms DESC);

-- 6. 合约持仓量与成交量（rubik, 按币）
CREATE TABLE IF NOT EXISTS okx_open_interest_volume (
    ccy        text NOT NULL,
    period     text NOT NULL,
    ts_ms      bigint NOT NULL,
    oi         numeric,
    vol        numeric,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_open_interest_volume PRIMARY KEY (ccy, period, ts_ms)
);

-- 7. 主动买入/卖出量（rubik）
CREATE TABLE IF NOT EXISTS okx_taker_volume (
    scope_kind  text NOT NULL,
    scope       text NOT NULL,
    market_type text NOT NULL DEFAULT '',
    period      text NOT NULL,
    ts_ms       bigint NOT NULL,
    sell_vol    numeric,
    buy_vol     numeric,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_taker_volume PRIMARY KEY (scope_kind, scope, market_type, period, ts_ms),
    CONSTRAINT ck_okx_taker_volume_scope_kind CHECK (scope_kind IN ('CCY', 'INST'))
);
CREATE INDEX IF NOT EXISTS idx_okx_taker_volume_lookup ON okx_taker_volume (scope, period, scope_kind, ts_ms DESC);

-- 8. 持仓量快照（public/open-interest，仅当前值）
CREATE TABLE IF NOT EXISTS okx_open_interest (
    inst_id    text NOT NULL,
    ts_ms      bigint NOT NULL,
    inst_type  text,
    oi         numeric,
    oi_ccy     numeric,
    oi_usd     numeric,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT pk_okx_open_interest PRIMARY KEY (inst_id, ts_ms)
);

-- 9. 补拉作业
CREATE TABLE IF NOT EXISTS okx_backfill_job (
    id           bigserial PRIMARY KEY,
    data_type    text NOT NULL,
    request      jsonb,
    status       text NOT NULL DEFAULT 'PENDING',
    task_total   integer NOT NULL DEFAULT 0,
    task_done    integer NOT NULL DEFAULT 0,
    task_failed  integer NOT NULL DEFAULT 0,
    rows_written bigint NOT NULL DEFAULT 0,
    error        text,
    created_at   timestamptz NOT NULL DEFAULT now(),
    started_at   timestamptz,
    finished_at  timestamptz,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_job_status CHECK (status IN ('PENDING', 'RUNNING', 'PAUSED', 'DONE', 'FAILED', 'CANCELED'))
);
CREATE INDEX IF NOT EXISTS idx_okx_job_status ON okx_backfill_job (status, created_at DESC);

-- 10. 补拉子任务（一个 job 拆成多个可独立续跑的 task）
CREATE TABLE IF NOT EXISTS okx_backfill_task (
    id           bigserial PRIMARY KEY,
    job_id       bigint NOT NULL REFERENCES okx_backfill_job (id) ON DELETE CASCADE,
    task_key     text NOT NULL,
    params       jsonb,
    status       text NOT NULL DEFAULT 'PENDING',
    cursor_ms    bigint,
    page_count   integer NOT NULL DEFAULT 0,
    rows_written bigint NOT NULL DEFAULT 0,
    attempts     integer NOT NULL DEFAULT 0,
    truncated    boolean NOT NULL DEFAULT false,
    last_error   text,
    started_at   timestamptz,
    finished_at  timestamptz,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_okx_task_key UNIQUE (job_id, task_key),
    CONSTRAINT ck_okx_task_status CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'FAILED', 'SKIPPED'))
);
CREATE INDEX IF NOT EXISTS idx_okx_task_job_status ON okx_backfill_task (job_id, status);

-- 11. 增量同步水位
CREATE TABLE IF NOT EXISTS okx_sync_cursor (
    cursor_key text PRIMARY KEY,
    last_ts_ms bigint,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- 12. 上游调用日志（okx.api-log.enabled 可关）
CREATE TABLE IF NOT EXISTS okx_api_call_log (
    id           bigserial PRIMARY KEY,
    endpoint     text NOT NULL,
    inst_id      text,
    http_status  integer,
    okx_code     text,
    okx_msg      text,
    row_count    integer,
    elapsed_ms   bigint,
    requested_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_api_call_log_time ON okx_api_call_log (requested_at DESC);

-- 13. 结构迁移账本（db/migrations/*.sql 的已应用记录，见 config/SchemaMigrationRunner）
CREATE TABLE IF NOT EXISTS okx_schema_migration (
    id          text PRIMARY KEY,
    checksum    text NOT NULL,
    duration_ms bigint,
    applied_at  timestamptz NOT NULL DEFAULT now()
);

-- =====================================================================
-- 策略相关（阶段 C）：最小下单量 / 策略 / 回测 / 影子 / 健康度 / 组合快照
-- 数值列统一 double precision（价格/金额/比率，回测里做浮点运算，8 字节省空间）
-- =====================================================================

-- 14. 最小下单量快照（由 market/tickers + okx_instrument 计算，见 MinOrderService）
CREATE TABLE IF NOT EXISTS okx_min_order (
    inst_id                    text PRIMARY KEY,
    inst_type                  text,
    settle_ccy                 text,
    ct_val                     double precision,
    ct_val_ccy                 text,
    ct_mult                    double precision,
    lot_sz                     double precision,
    min_sz                     double precision,
    tick_sz                    double precision,
    ref_px                     double precision,
    notional_per_contract_usd  double precision,
    min_notional_usd           double precision,
    min_lots                   double precision,
    tradable                   boolean NOT NULL DEFAULT false,
    note                       text,
    refreshed_at               timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_min_order_tradable ON okx_min_order (tradable, inst_id);

-- 15. 策略定义（params 为完整参数字典，universe 为币种/合约清单 JSON）
CREATE TABLE IF NOT EXISTS okx_strategy (
    id            bigserial PRIMARY KEY,
    name          text NOT NULL,
    status        text NOT NULL DEFAULT 'DRAFT',
    params        jsonb NOT NULL DEFAULT '{}'::jsonb,
    universe      jsonb,
    mode          text NOT NULL DEFAULT 'SHADOW',
    capital_per_coin_usd double precision,
    source_run_id bigint,
    note          text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_okx_strategy_name UNIQUE (name),
    CONSTRAINT ck_okx_strategy_status CHECK (status IN ('DRAFT', 'CANDIDATE', 'PROMOTED', 'ARCHIVED', 'STOPPED'))
);

-- 16. 回测批次（一次提交 = 一个 run，内含若干参数组合）
CREATE TABLE IF NOT EXISTS okx_backtest_run (
    id            bigserial PRIMARY KEY,
    strategy_id   bigint REFERENCES okx_strategy (id) ON DELETE SET NULL,
    label         text,
    status        text NOT NULL DEFAULT 'PENDING',
    bar           text,
    start_ms      bigint,
    end_ms        bigint,
    params        jsonb,
    phase         text,
    request       jsonb,
    coin_total    integer NOT NULL DEFAULT 0,
    coin_done     integer NOT NULL DEFAULT 0,
    combos_total  integer NOT NULL DEFAULT 0,
    combos_done   integer NOT NULL DEFAULT 0,
    best_result_id bigint,
    error         text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    started_at    timestamptz,
    finished_at   timestamptz,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_bt_run_status CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'FAILED', 'CANCELED'))
);
CREATE INDEX IF NOT EXISTS idx_okx_bt_run_status ON okx_backtest_run (status, created_at DESC);

-- 17. 回测结果（每个参数组合一行）
CREATE TABLE IF NOT EXISTS okx_backtest_result (
    id                 bigserial PRIMARY KEY,
    run_id             bigint NOT NULL REFERENCES okx_backtest_run (id) ON DELETE CASCADE,
    param_key          text NOT NULL,
    params             jsonb,
    inst_id            text,
    segment            text NOT NULL DEFAULT 'FULL',
    metrics            jsonb,
    coin_count         integer NOT NULL DEFAULT 0,
    trade_count        integer NOT NULL DEFAULT 0,
    win_rate           double precision,
    gross_pnl          double precision,
    fee_paid           double precision,
    funding_paid       double precision,
    net_pnl            double precision,
    net_pnl_pct        double precision,
    max_drawdown_pct   double precision,
    sharpe             double precision,
    liquidation_count  integer NOT NULL DEFAULT 0,
    oos_net_pnl        double precision,
    oos_net_pnl_pct    double precision,
    verdict            text,
    rank               integer,
    created_at         timestamptz NOT NULL DEFAULT now()
);
-- 同一参数组合可以同时有聚合行（segment='ALL'）与单币明细行（segment='COIN'）：
-- 唯一索引 uq_okx_bt_result_key 依赖 007 新增的 inst_id/segment 列，由
-- db/migrations/008_backtest_result_keys.sql 统一创建（升级库上 schema.sql 先于迁移执行）。
CREATE INDEX IF NOT EXISTS idx_okx_bt_result_run ON okx_backtest_result (run_id, rank);
-- (run_id, inst_id, segment) 索引依赖 007 迁移新增的 inst_id/segment 列，统一由
-- db/migrations/007_strategy_backtest_columns.sql 创建；schema.sql 在升级库上先于迁移执行，
-- 这里不能引用尚未补齐的列，否则启动即报 "字段 inst_id 不存在"。

-- 18. 回测逐笔成交
CREATE TABLE IF NOT EXISTS okx_backtest_trade (
    id            bigserial PRIMARY KEY,
    run_id        bigint NOT NULL REFERENCES okx_backtest_run (id) ON DELETE CASCADE,
    result_id     bigint REFERENCES okx_backtest_result (id) ON DELETE CASCADE,
    inst_id       text NOT NULL,
    side          text,
    layers        integer NOT NULL DEFAULT 1,
    avg_entry     double precision,
    first_entry_px double precision,
    max_adverse_pct double precision,
    entry_ts_ms   bigint,
    exit_ts_ms    bigint,
    entry_px      double precision,
    exit_px       double precision,
    sz            double precision,
    notional_usd  double precision,
    pnl           double precision,
    pnl_pct       double precision,
    fee           double precision,
    funding_paid  double precision,
    exit_reason   text,
    created_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_bt_trade_result ON okx_backtest_trade (result_id, entry_ts_ms);
CREATE INDEX IF NOT EXISTS idx_okx_bt_trade_run ON okx_backtest_trade (run_id, inst_id);

-- 19. 回测资金曲线（每个组合按时间点一行）
CREATE TABLE IF NOT EXISTS okx_backtest_equity (
    result_id     bigint NOT NULL REFERENCES okx_backtest_result (id) ON DELETE CASCADE,
    ts_ms         bigint NOT NULL,
    equity        double precision,
    drawdown_pct  double precision,
    CONSTRAINT pk_okx_bt_equity PRIMARY KEY (result_id, ts_ms)
);

-- 20. 影子单（SHADOW 模式下的决策记录，不触达交易所）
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

CREATE TABLE IF NOT EXISTS okx_shadow_order (
    id            bigserial PRIMARY KEY,
    strategy_id   bigint,
    inst_id       text NOT NULL,
    side          text,
    ord_type      text,
    sz            double precision,
    px            double precision,
    notional_usd  double precision,
    status        text NOT NULL DEFAULT 'NEW',
    reason        text,
    signal_ts_ms  bigint,
    decided_at    timestamptz NOT NULL DEFAULT now(),
    trade_id      bigint,
    action        text,
    source        text DEFAULT 'SHADOW',
    fee_usd       double precision,
    funding_usd   double precision,
    gross_pnl_usd double precision,
    realized_pnl_usd double precision,
    client_order_id text,
    CONSTRAINT ck_okx_shadow_order_status CHECK (status IN ('NEW', 'FILLED', 'REJECTED', 'CANCELED'))
);
CREATE INDEX IF NOT EXISTS idx_okx_shadow_order_time ON okx_shadow_order (decided_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_shadow_order_inst ON okx_shadow_order (inst_id, decided_at DESC);

-- 21. 影子持仓（本地账本，含保证金与强平价估算）
CREATE TABLE IF NOT EXISTS okx_shadow_position (
    id             bigserial PRIMARY KEY,
    strategy_id    bigint,
    inst_id        text NOT NULL,
    side           text NOT NULL,
    sz             double precision NOT NULL,
    entry_px       double precision,
    mark_px        double precision,
    notional_usd   double precision,
    unrealized_pnl double precision,
    leverage       double precision,
    liq_px         double precision,
    margin_usd     double precision,
    status         text NOT NULL DEFAULT 'OPEN',
    opened_at      timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),
    closed_at      timestamptz,
    param_fingerprint text,
    owner_key      text,
    exit_px        double precision,
    realized_pnl_usd double precision,
    gross_pnl_usd  double precision,
    fee_usd        double precision,
    funding_usd    double precision,
    close_reason   text,
    layers_count   integer,
    reentry_blocked_until timestamptz,
    CONSTRAINT ck_okx_shadow_pos_status CHECK (status IN ('OPEN', 'CLOSED'))
);
CREATE INDEX IF NOT EXISTS idx_okx_shadow_pos_status ON okx_shadow_position (status, inst_id);
-- 参数指纹去重（026）：同币同方向的同参策略只留一份影子样本
CREATE INDEX IF NOT EXISTS idx_okx_shadow_pos_fingerprint
    ON okx_shadow_position (inst_id, side, param_fingerprint)
    WHERE status = 'OPEN';

-- 22. 策略健康度检查（@Scheduled 每 60s 一轮，每次每规则一行）
CREATE TABLE IF NOT EXISTS okx_health_check (
    id         bigserial PRIMARY KEY,
    checked_at timestamptz NOT NULL DEFAULT now(),
    rule       text NOT NULL,
    level      text NOT NULL,
    scope      text,
    inst_id    text,
    message    text,
    metric     jsonb,
    object_kind        text,
    object_id          text,
    k_value            double precision,
    p_value            double precision,
    blocking           boolean NOT NULL DEFAULT false,
    confirmation_count integer NOT NULL DEFAULT 0,
    CONSTRAINT ck_okx_health_level CHECK (level IN ('OK', 'WARN', 'FAIL', 'UNKNOWN'))
);
-- 老库（表已存在）走 CREATE TABLE IF NOT EXISTS 不会补列，但下面的索引/约束要用到 V3 新列，
-- 所以这里显式幂等补列，与 db/migrations/017_health_coin_profile.sql 的第 154-167 行等价。
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS object_kind text;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS object_id text;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS k_value double precision;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS p_value double precision;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS blocking boolean NOT NULL DEFAULT false;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS confirmation_count integer NOT NULL DEFAULT 0;
ALTER TABLE okx_health_check DROP CONSTRAINT IF EXISTS ck_okx_health_level;
ALTER TABLE okx_health_check
    ADD CONSTRAINT ck_okx_health_level CHECK (level IN ('OK', 'WARN', 'FAIL', 'UNKNOWN'));
CREATE INDEX IF NOT EXISTS idx_okx_health_time ON okx_health_check (checked_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_rule ON okx_health_check (rule, checked_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_object ON okx_health_check (object_kind, object_id, checked_at DESC);
COMMENT ON COLUMN okx_health_check.level IS
    'OK / WARN / FAIL / UNKNOWN；UNKNOWN 只能由「数据不可用」产生，不能由「算不出来」产生';
COMMENT ON COLUMN okx_health_check.blocking IS
    'true 才允许阻断下单；advisory 级结论 blocking=false，只提示不动交易';
COMMENT ON COLUMN okx_health_check.k_value IS
    '本条判定用的归一化距离（几倍 sigma），与币种无关，便于复盘阈值';
COMMENT ON COLUMN okx_health_check.p_value IS
    'H 小时窗口内被击穿的概率 P = 2*Φ(-k)；没有概率语义的规则留空';

-- 22b. 数据质量快照（每日 00:10 UTC 留档：缺口 C1/C2、合法性 C4、对齐 C5、聚合一致性 C6）
-- 与 db/migrations/011_daily_martingale.sql 等价：全新库建表在这里，老库靠迁移补齐。
CREATE TABLE IF NOT EXISTS okx_data_quality_snapshot (
    id          bigserial PRIMARY KEY,
    bar         text NOT NULL,
    scope       text NOT NULL,
    inst_id     text,
    checked_at  timestamptz NOT NULL DEFAULT now(),
    window_start_ms bigint,
    window_end_ms   bigint,
    missing_count   integer NOT NULL DEFAULT 0,
    gap_count       integer NOT NULL DEFAULT 0,
    bad_ohlc_count  integer NOT NULL DEFAULT 0,
    misaligned_count integer NOT NULL DEFAULT 0,
    agg_mismatch_count integer NOT NULL DEFAULT 0,
    stale_sec       bigint,
    status      text NOT NULL,
    detail      jsonb NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX IF NOT EXISTS idx_okx_dq_checked ON okx_data_quality_snapshot (checked_at DESC, bar);

-- 23. 组合快照（权益/可用/持仓数/名义敞口）
CREATE TABLE IF NOT EXISTS okx_portfolio_snapshot (
    id                 bigserial PRIMARY KEY,
    ts_ms              bigint NOT NULL,
    equity_usd         double precision,
    available_usd      double precision,
    position_count     integer,
    gross_notional_usd double precision,
    net_notional_usd   double precision,
    unrealized_pnl_usd double precision,
    detail             jsonb,
    created_at         timestamptz NOT NULL DEFAULT now(),
    initial_capital_usd double precision,
    cash_usd           double precision,
    margin_used_usd    double precision,
    realized_pnl_usd   double precision,
    fees_usd           double precision,
    funding_usd        double precision,
    open_entry_fee_usd double precision,
    CONSTRAINT uq_okx_portfolio_ts UNIQUE (ts_ms)
);

-- 23b. 实盘账户权益快照（回撤判据专用，与影子账本 okx_portfolio_snapshot 分开，避免两本账混算）
CREATE TABLE IF NOT EXISTS okx_account_equity_snapshot (
    ts_ms          bigint PRIMARY KEY,
    equity_usd     double precision NOT NULL,
    available_usd  double precision,
    position_count integer,
    created_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_account_equity_snapshot_ts ON okx_account_equity_snapshot (ts_ms DESC);

-- 24. 凭证保险库（OKX API Key/Secret/Passphrase 只以 AES-256-GCM 密文入库，单行 id=1）
-- 与 db/migrations/009_credential_vault.sql 等价：全新库建表在这里，老库靠迁移补齐。
CREATE TABLE IF NOT EXISTS okx_credential_vault (
    id             integer PRIMARY KEY,
    label          text NOT NULL DEFAULT 'OkexAlpha',
    api_key_enc    text NOT NULL,
    secret_key_enc text NOT NULL,
    passphrase_enc text NOT NULL,
    key_version    integer NOT NULL DEFAULT 1,
    updated_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_credential_vault_single_row CHECK (id = 1)
);
COMMENT ON TABLE okx_credential_vault IS
    'OKX API 凭证保险库：三件套均为 AES-256-GCM 密文（v1:base64(nonce||ct||tag)）；主密钥来自环境变量 OKX_MASTER_KEY';
COMMENT ON COLUMN okx_credential_vault.label IS 'Key 备注名，非机密（默认 OkexAlpha）';

-- 25. 交易所委托订单镜像（pending + orders-history + orders-history-archive，按 ordId UPSERT）
-- 与 db/migrations/012_exchange_mirror.sql 等价：全新库建表在这里，老库靠迁移补齐。
CREATE TABLE IF NOT EXISTS okx_exchange_order (
    ord_id        text PRIMARY KEY,
    cl_ord_id     text,
    inst_id       text NOT NULL,
    inst_type     text,
    td_mode       text,
    side          text,
    pos_side      text,
    ord_type      text,
    sz            double precision,
    px            double precision,
    avg_px        double precision,
    fill_sz       double precision,
    state         text,
    lever         double precision,
    fee           double precision,
    fee_ccy       text,
    pnl           double precision,
    reduce_only   boolean,
    algo_id       text,
    cancel_source text,
    c_time_ms     bigint,
    u_time_ms     bigint,
    archived      boolean NOT NULL DEFAULT false,
    synced_at     timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_order_time ON okx_exchange_order (c_time_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_order_inst ON okx_exchange_order (inst_id, c_time_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_order_state ON okx_exchange_order (state, c_time_ms DESC);

-- 26. 交易所已平仓仓位镜像（positions-history，按合约+模式+方向+开平时间 UPSERT）
CREATE TABLE IF NOT EXISTS okx_exchange_position (
    id            bigserial PRIMARY KEY,
    inst_id       text NOT NULL,
    inst_type     text,
    mgn_mode      text NOT NULL DEFAULT '',
    pos_side      text NOT NULL DEFAULT '',
    type          text,
    lever         double precision,
    open_avg_px   double precision,
    close_avg_px  double precision,
    mark_px       double precision,
    pnl           double precision,
    pnl_ratio     double precision,
    realized_pnl  double precision,
    fee           double precision,
    funding_fee   double precision,
    liq_px        double precision,
    c_time_ms     bigint NOT NULL DEFAULT 0,
    u_time_ms     bigint NOT NULL DEFAULT 0,
    synced_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_okx_exchange_position UNIQUE (inst_id, mgn_mode, pos_side, c_time_ms, u_time_ms)
);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_position_time ON okx_exchange_position (c_time_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_position_inst ON okx_exchange_position (inst_id, c_time_ms DESC);

-- 27. 交易所逐笔成交镜像（fills-history，按 tradeId UPSERT）
CREATE TABLE IF NOT EXISTS okx_exchange_fill (
    trade_id     text PRIMARY KEY,
    ord_id       text,
    inst_id      text NOT NULL,
    inst_type    text,
    side         text,
    pos_side     text,
    fill_sz      double precision,
    fill_px      double precision,
    fill_time_ms bigint,
    fee          double precision,
    fee_ccy      text,
    exec_type    text,
    tag          text,
    pnl          double precision,
    synced_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_fill_time ON okx_exchange_fill (fill_time_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_fill_inst ON okx_exchange_fill (inst_id, fill_time_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_exchange_fill_order ON okx_exchange_fill (ord_id);

COMMENT ON TABLE okx_exchange_order IS
    'OKX 委托订单本地镜像（pending + orders-history + orders-history-archive），按 ordId UPSERT；当前挂单同步后清理不在快照里的残留 live 行';
COMMENT ON TABLE okx_exchange_position IS
    'OKX 已平仓仓位本地镜像（positions-history），按合约+模式+方向+开平时间 UPSERT';
COMMENT ON TABLE okx_exchange_fill IS
    'OKX 逐笔成交本地镜像（fills-history），按 tradeId UPSERT';

-- 运行期开关（页面切换，重启保持）：首个使用者是交易模式 trading.mode。
-- 没有行 = 跟随 yml 的 okx.strategy.trading.mode；由 db/migrations/013_runtime_setting.sql 补进升级库。
CREATE TABLE IF NOT EXISTS okx_runtime_setting (
    setting_key   text PRIMARY KEY,
    setting_value text NOT NULL,
    note          text,
    updated_by    text,
    updated_at    timestamptz NOT NULL DEFAULT now()
);
COMMENT ON TABLE okx_runtime_setting IS '运行期开关键值表（页面写入、启动读回）；trading.mode 的第一来源';

-- 28. 按币画像快照（健康度 V3）：每币每次刷新递增一版，历史版本保留用于复盘「当时用的阈值」。
-- 与 db/migrations/017_health_coin_profile.sql 等价：全新库建表在这里，老库靠迁移补齐。
CREATE TABLE IF NOT EXISTS okx_coin_profile (
    inst_id              text        NOT NULL,
    profile_version      integer     NOT NULL,
    computed_at          timestamptz NOT NULL DEFAULT now(),
    window_start_ms      bigint,
    window_end_ms        bigint,
    sigma_1h_pct         double precision,
    sigma_pctl_30d       double precision,
    atr_pct_1m           double precision,
    jump_count_30d       integer,
    up_down_asym         double precision,
    vol_regime           text,
    er_30m               double precision,
    er_4h                double precision,
    max_adverse_bounce_30d double precision,
    range_duration_p50_ms bigint,
    spread_bps_med       double precision,
    spread_bps_p99       double precision,
    turnover_usd_24h     double precision,
    liq_tier             text,
    depth_ratio          double precision,
    mark_vs_last_bps     double precision,
    mark_vs_candle_bps   double precision,
    exit_impact_bps      double precision,
    funding_pctl_50      double precision,
    funding_pctl_95      double precision,
    oi_change_24h_pct    double precision,
    ls_ratio_pctl        double precision,
    sample_days          integer,
    threshold_source     text,
    insufficient         boolean     NOT NULL DEFAULT false,
    ct_val               numeric,
    lot_sz               numeric,
    min_sz               numeric,
    min_notional_usd     double precision,
    max_lever            double precision,
    quality              text,
    detail               jsonb       NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (inst_id, profile_version)
);
CREATE INDEX IF NOT EXISTS idx_okx_coin_profile_latest ON okx_coin_profile (inst_id, computed_at DESC);
COMMENT ON TABLE okx_coin_profile IS
    '按币画像快照（健康度 V3）：每币每次刷新递增一版，历史版本保留用于复盘「当时用的阈值」';
COMMENT ON COLUMN okx_coin_profile.insufficient IS
    '样本不足（上市 <7d 或有效样本 <200 根）：该币所有规则最高只能到 WATCH，永不判 CRITICAL';
COMMENT ON COLUMN okx_coin_profile.threshold_source IS
    '阈值来源 SELF(自身 30d 样本充足) / PEER(同类收缩 50%) / GLOBAL(全市场兜底)；前端必须展示';

-- 29. 健康度跨轮状态机：每个 (对象, 规则) 一行，承载持续性确认计数、迟滞上一级与人工 pin。
-- 与 db/migrations/017_health_coin_profile.sql 等价。
CREATE TABLE IF NOT EXISTS okx_health_state (
    object_kind          text        NOT NULL,
    object_id            text        NOT NULL,
    rule                 text        NOT NULL,
    level                text        NOT NULL,
    prev_level           text,
    confirmation_count   integer     NOT NULL DEFAULT 0,
    release_count        integer     NOT NULL DEFAULT 0,
    last_seen_at         timestamptz,
    pinned_until         timestamptz,
    pinned_by            text,
    suppressed_level     text,
    metric               jsonb       NOT NULL DEFAULT '{}'::jsonb,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (object_kind, object_id, rule)
);
CREATE INDEX IF NOT EXISTS idx_okx_health_state_level ON okx_health_state (level, updated_at DESC);
COMMENT ON TABLE okx_health_state IS
    '健康度跨轮状态机：每个 (对象, 规则) 一行，承载持续性确认计数、迟滞上一级与人工 pin';
COMMENT ON COLUMN okx_health_state.release_count IS
    '连续「判定已回落」的轮数；达到阈值才真正降低级别，用于迟滞防抖（db/migrations/019_health_state_release.sql）';

-- 30. 健康度判定流水 + 事后回填：每条告警都能回答「后来风险发生了吗」，用于校准阈值与统计误报率。
-- 与 db/migrations/017_health_coin_profile.sql 等价。
CREATE TABLE IF NOT EXISTS okx_health_verdict (
    id                   bigserial PRIMARY KEY,
    checked_at           timestamptz NOT NULL DEFAULT now(),
    object_kind          text        NOT NULL,
    object_id            text        NOT NULL,
    rule                 text        NOT NULL,
    level                text        NOT NULL,
    blocking             boolean     NOT NULL DEFAULT false,
    k_value              double precision,
    p_value              double precision,
    profile_version      integer,
    bot_params_version   integer,
    data_quality         text,
    message              text,
    metric               jsonb       NOT NULL DEFAULT '{}'::jsonb,
    action_taken         text,
    outcome_1h           text,
    outcome_4h           text,
    outcome_24h          text,
    outcome_checked_at   timestamptz
);
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_object ON okx_health_verdict (object_kind, object_id, checked_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_rule ON okx_health_verdict (rule, checked_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_pending ON okx_health_verdict (checked_at) WHERE outcome_24h IS NULL;
COMMENT ON TABLE okx_health_verdict IS
    '健康度判定流水 + 事后回填：每条告警都能回答「后来风险发生了吗」，用于校准阈值与计算误报率';
COMMENT ON COLUMN okx_health_verdict.k_value IS
    '归一化距离 k = |mark - 目标价| / mark / (sigma1h)，k 越小越危险；与币种无关，可直接横向比较';
COMMENT ON COLUMN okx_health_verdict.p_value IS
    'H 小时窗口内被击穿的概率 P = 2*Φ(-k)，H 默认 4 小时';

-- 31. OKX 合约马丁机器人本地注册表：algoId ↔ 建仓参数快照。
-- 与 db/migrations/018_dca_bot.sql 等价。
CREATE TABLE IF NOT EXISTS okx_dca_bot (
    algo_id              text        PRIMARY KEY,
    inst_id              text        NOT NULL,
    algo_ord_type        text        NOT NULL DEFAULT 'contract_dca',
    side                 text,
    state                text,
    state_since          timestamptz,
    params_snapshot      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    params_version       integer     NOT NULL DEFAULT 1,
    investment_usd       double precision,
    notional_usd         double precision,
    profile_version_at_create integer,
    created_at_ms        bigint,
    discovered_at        timestamptz NOT NULL DEFAULT now(),
    last_seen_at         timestamptz,
    closed_at            timestamptz,
    stop_reason          text,
    source               text        NOT NULL DEFAULT 'CREATE'
);
CREATE INDEX IF NOT EXISTS idx_okx_dca_bot_inst ON okx_dca_bot (inst_id, state);
CREATE INDEX IF NOT EXISTS idx_okx_dca_bot_live ON okx_dca_bot (last_seen_at DESC) WHERE closed_at IS NULL;
COMMENT ON TABLE okx_dca_bot IS
    'OKX 合约马丁机器人本地注册表：algoId ↔ 建仓参数快照，是参数漂移与机器人消失对账的唯一依据';
COMMENT ON COLUMN okx_dca_bot.params_snapshot IS
    '建仓时刻提交给 OKX 的完整参数；与交易所实际参数不一致即 DCA_PARAM_DRIFT';
COMMENT ON COLUMN okx_dca_bot.source IS
    'CREATE = 本系统下单后落库；DISCOVERED = 对账时从交易所发现（网页手工建、历史遗留）';

-- 32. 健康度处置动作流水：动作后冷却（G4）与「这个仓位被自动平过几次」的唯一依据。
-- 与 db/migrations/021_health_action_log.sql 等价。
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

-- 33. 运行中订单的权益曲线：每个运行项（持仓 / 马丁机器人 / 影子策略）一分钟一个采样点。
-- 与 db/migrations/022_running_equity.sql 等价。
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
    '预留明细位：当前采样不写内容，恒为默认空对象 {}';

-- 34~36. 筛选开单（StrategyScreener）三张表。
-- 与 db/migrations/023_strategy_screener.sql / 024_screener_schema_sync.sql 等价：
-- 跑迁移的库和只跑 auto-init 的库必须得到同一套表，改一处就要同时改另一处。
CREATE TABLE IF NOT EXISTS okx_screen_snapshot (
    id             bigserial PRIMARY KEY,
    run_id         text NOT NULL,
    created_at_ms  bigint NOT NULL,
    universe_size  integer NOT NULL,
    passed_count   integer NOT NULL,
    rejected_count integer NOT NULL,
    weights        jsonb NOT NULL DEFAULT '{}'::jsonb,
    params         jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at     timestamptz NOT NULL DEFAULT now(),
    UNIQUE (run_id)
);

CREATE INDEX IF NOT EXISTS idx_okx_screen_snapshot_time
    ON okx_screen_snapshot (created_at_ms DESC);

COMMENT ON TABLE okx_screen_snapshot IS
    '筛选快照：每轮筛选一行，记录当轮的权重、参数与池子规模，只追加不覆盖（同 run_id 幂等）';
COMMENT ON COLUMN okx_screen_snapshot.weights IS
    '本轮打分权重快照：权重是配置项，改配置后旧快照必须还能解释自己的分数';
COMMENT ON COLUMN okx_screen_snapshot.params IS
    '本轮硬过滤阈值快照（最小上市天数、点差上限、深度下限、覆盖率下限等）';

CREATE TABLE IF NOT EXISTS okx_screen_row (
    id           bigserial PRIMARY KEY,
    snapshot_id  bigint NOT NULL REFERENCES okx_screen_snapshot (id) ON DELETE CASCADE,
    inst_id      text NOT NULL,
    score        double precision,
    rank         integer,
    passed       boolean NOT NULL,
    reject_code  text,
    components   jsonb NOT NULL DEFAULT '{}'::jsonb,
    UNIQUE (snapshot_id, inst_id)
);

CREATE INDEX IF NOT EXISTS idx_okx_screen_row_snapshot
    ON okx_screen_row (snapshot_id, passed, rank);
CREATE INDEX IF NOT EXISTS idx_okx_screen_row_inst
    ON okx_screen_row (inst_id, snapshot_id DESC);

COMMENT ON TABLE okx_screen_row IS
    '筛选明细：本轮池子里每个币的分数与去留原因；被过滤掉的币也落行，否则无法回答「为什么没选它」';
COMMENT ON COLUMN okx_screen_row.reject_code IS
    '硬过滤命中码：NOT_USDT_SWAP / TOO_YOUNG / LEVER_TOO_LOW / NO_PROFILE / PROFILE_INSUFFICIENT / PROFILE_STALE / TOO_ILLIQUID / SPREAD_TOO_WIDE / BOOK_TOO_THIN / NOT_TRADABLE / DATA_INSUFFICIENT；通过为 null';
COMMENT ON COLUMN okx_screen_row.components IS
    '各因子原始值（turnover_usd_24h / spread_bps_med / exit_impact_bps / sigma_1h_pct / max_adverse_bounce_30d）与对应分位，便于复盘权重';

CREATE TABLE IF NOT EXISTS okx_entry_signal (
    id                 bigserial PRIMARY KEY,
    snapshot_id        bigint REFERENCES okx_screen_snapshot (id) ON DELETE SET NULL,
    inst_id            text NOT NULL,
    side               text NOT NULL,
    rule               text NOT NULL,
    score              double precision,
    rank               integer,
    price_at_signal    double precision,
    signal_ts_ms       bigint NOT NULL,
    ttl_ms             bigint NOT NULL,
    status             text NOT NULL DEFAULT 'PENDING',
    reject_reason      text,
    shadow_position_id bigint,
    created_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_okx_entry_signal_status
        CHECK (status IN ('PENDING', 'TAKEN', 'EXPIRED', 'REJECTED')),
    CONSTRAINT ck_okx_entry_signal_side
        CHECK (side IN ('LONG', 'SHORT'))
);

CREATE INDEX IF NOT EXISTS idx_okx_entry_signal_status
    ON okx_entry_signal (status, signal_ts_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_entry_signal_inst
    ON okx_entry_signal (inst_id, signal_ts_ms DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_entry_signal_snapshot_inst
    ON okx_entry_signal (snapshot_id, inst_id);

COMMENT ON TABLE okx_entry_signal IS
    '入场信号：由某轮筛选的 Top-N 派生，带 TTL 与状态机；信号是「建议」，开单是另一件事，二者必须分开记';
COMMENT ON COLUMN okx_entry_signal.snapshot_id IS
    '派生它的筛选快照；快照被清理时置空而不是级联删除——信号本身仍是已发生的事实';
COMMENT ON COLUMN okx_entry_signal.status IS
    'PENDING 待采纳 / TAKEN 已开单 / EXPIRED 已过期 / REJECTED 被门禁或风控拒绝';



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
