-- 023: 筛选开单（StrategyScreener）三张表
--
-- 为什么单独三张表：这一条流水线是「先筛出一批币 → 给 Top-N 出信号 → 信号被采纳才开单」。
-- 三段之间必须能各自复盘：
--   1) okx_screen_snapshot 记录「这一轮用什么权重、什么参数、扫了多大池子」；
--   2) okx_screen_row 记录「每个币这一轮的分数与是否被硬过滤拦下、拦在哪一条」——
--      没有它，事后只能看到 Top-N，看不到「差一点进来的那个币是被哪条规则挡的」；
--   3) okx_entry_signal 记录「信号什么时候出、价格多少、多久过期、最后有没有被采纳」。
-- 把三者合成一张表会让「同一轮里落选币的原因」和「信号生命周期的状态变更」互相覆盖。
--
-- 口径约定：时间列一律 bigint 毫秒（和解、快照的 created_at_ms 同名同义），
-- 另留 created_at timestamptz 记写入时刻；金额/分数一律 double precision；明细一律 jsonb。
-- 快照与行是「纯追加的观测」，被删就删干净（ON DELETE CASCADE）；
-- 信号是业务状态，快照没了也要留着，所以 snapshot_id 用 ON DELETE SET NULL。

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

COMMENT ON TABLE okx_screen_snapshot IS
    '筛选快照：每轮筛选一行，记录当轮的权重、参数与池子规模，只追加不覆盖（同 run_id 幂等）';
COMMENT ON COLUMN okx_screen_snapshot.run_id IS
    '一次筛选运行的 UUID；重跑同一 run_id 表示同一次运行的补偿写，UNIQUE 防重';
COMMENT ON COLUMN okx_screen_snapshot.created_at_ms IS
    '判定时刻（毫秒）：产出这份快照时用的「现在」，复盘时以它为准而不是 created_at';
COMMENT ON COLUMN okx_screen_snapshot.weights IS
    '本轮打分权重快照：权重是配置项，改配置后旧快照必须还能解释自己的分数';
COMMENT ON COLUMN okx_screen_snapshot.params IS
    '本轮硬过滤阈值快照（最小上市天数、点差上限、深度下限、覆盖率下限等）';

CREATE INDEX IF NOT EXISTS idx_okx_screen_snapshot_time
    ON okx_screen_snapshot (created_at_ms DESC);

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

COMMENT ON TABLE okx_screen_row IS
    '筛选明细：本轮池子里每个币的分数与去留原因；被过滤掉的币也落行，否则无法回答「为什么没选它」';
COMMENT ON COLUMN okx_screen_row.score IS
    '综合分（0~100）：五个因子的分位线性加权；未通过硬过滤时为 null（不打分，避免用假分数排序）';
COMMENT ON COLUMN okx_screen_row.rank IS
    '本轮通过者的名次（1 起）；未通过为 null';
COMMENT ON COLUMN okx_screen_row.reject_code IS
    '硬过滤命中码：NOT_USDT_SWAP / TOO_YOUNG / LEVER_TOO_LOW / NO_PROFILE / PROFILE_INSUFFICIENT / PROFILE_STALE / TOO_ILLIQUID / SPREAD_TOO_WIDE / BOOK_TOO_THIN / NOT_TRADABLE / DATA_INSUFFICIENT；通过为 null';
COMMENT ON COLUMN okx_screen_row.components IS
    '各因子原始值（turnover_usd_24h / spread_bps_med / exit_impact_bps / sigma_1h_pct / max_adverse_bounce_30d）与对应分位，便于复盘权重';

CREATE INDEX IF NOT EXISTS idx_okx_screen_row_snapshot
    ON okx_screen_row (snapshot_id, passed, rank);
CREATE INDEX IF NOT EXISTS idx_okx_screen_row_inst
    ON okx_screen_row (inst_id, snapshot_id DESC);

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

COMMENT ON TABLE okx_entry_signal IS
    '入场信号：由某轮筛选的 Top-N 派生，带 TTL 与状态机；信号是「建议」，开单是另一件事，二者必须分开记';
COMMENT ON COLUMN okx_entry_signal.snapshot_id IS
    '派生它的筛选快照；快照被清理时置空而不是级联删除——信号本身仍是已发生的事实';
COMMENT ON COLUMN okx_entry_signal.rule IS
    '产生该信号的入场规则名（复用 EntryRule 枚举名，首版恒为 ALWAYS_IN）';
COMMENT ON COLUMN okx_entry_signal.price_at_signal IS
    '出信号时的参考价（最新成交价）。用于事后算「从信号到成交的滑点是否吃掉利润」';
COMMENT ON COLUMN okx_entry_signal.ttl_ms IS
    '信号有效期（毫秒）：超过 signal_ts_ms + ttl_ms 仍未采纳即视为过期，不再允许开单';
COMMENT ON COLUMN okx_entry_signal.status IS
    'PENDING 待采纳 / TAKEN 已开单 / EXPIRED 已过期 / REJECTED 被门禁或风控拒绝';
COMMENT ON COLUMN okx_entry_signal.shadow_position_id IS
    'TAKEN 时对应的影子持仓 id；影子账本与信号通过它互相追溯';

CREATE INDEX IF NOT EXISTS idx_okx_entry_signal_status
    ON okx_entry_signal (status, signal_ts_ms DESC);
CREATE INDEX IF NOT EXISTS idx_okx_entry_signal_inst
    ON okx_entry_signal (inst_id, signal_ts_ms DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uq_okx_entry_signal_snapshot_inst
    ON okx_entry_signal (snapshot_id, inst_id);