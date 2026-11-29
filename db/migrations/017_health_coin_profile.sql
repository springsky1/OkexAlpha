-- 017_health_coin_profile：健康度 V3 的「按币画像 + 状态机 + 结论回溯」三张表
--
-- 背景：原健康度只有 9 条全局规则（强平距离固定 15%、距止损固定 2%、资金费固定 0.0005），
-- 对 BTC（1H 波动 ~0.45%）永不报警，对小币（1H 波动 ~3%）天天报警。V3 的核心是「常数只允许
-- 出现在数学硬边界与分位数秩上，其余阈值必须是该币自身波动/流动性的函数」，因此需要一个
-- 每币画像快照表承载 sigma / 盘口 / 成交额 / 档位等实测指标。
--
-- 三张表分工：
--   * okx_coin_profile  —— 画像快照（按 inst_id + version 递增留存，便于回溯「当时用的是哪一版阈值」）
--   * okx_health_state  —— 每个 (对象, 规则) 的跨轮状态（持续性确认计数 / 迟滞上一级 / 人工 pin）
--   * okx_health_verdict —— 每次判定落一行，并留 1h/4h/24h 回填位，用于「事后验证这条告警准不准」
--
-- 同时给 okx_health_check 补 4 列并放宽 level 约束：
--   * level 原只允许 OK/WARN/FAIL，V3 需要 UNKNOWN（数据不可用时不判风险，而不是判 OK）
--   * object_kind/object_id 让「按币」「按机器人」聚合成为可能（旧表只有 scope/inst_id）
--   * blocking 区分「只是提示」与「真的拦下单」——旧实现只要有一条 FAIL 就阻断全部下单，误杀率极高
--   * k_value 记录判定用的归一化距离（多少倍 sigma），复盘时能直接验证阈值合理性
--
-- 幂等：CREATE TABLE IF NOT EXISTS / ADD COLUMN IF NOT EXISTS / 约束先 DROP 再 ADD，重复执行无副作用。

CREATE TABLE IF NOT EXISTS okx_coin_profile (
    inst_id              text        NOT NULL,
    profile_version      integer     NOT NULL,
    computed_at          timestamptz NOT NULL DEFAULT now(),
    window_start_ms      bigint,
    window_end_ms        bigint,
    -- 波动：1H 对数收益样本标准差（百分数，1.2 表示 1.2%）
    sigma_1h_pct         double precision,
    -- 当前 sigma 在过去 30 天同币样本中的分位（0~1），用于识别「波动压缩/扩张」
    sigma_pctl_30d       double precision,
    atr_pct_1m           double precision,
    jump_count_30d       integer,
    up_down_asym         double precision,
    vol_regime           text,
    -- 趋势效率（Kaufman 效率比）：1 = 单边走，0 = 来回震
    er_30m               double precision,
    er_4h                double precision,
    max_adverse_bounce_30d double precision,
    range_duration_p50_ms bigint,
    -- 流动性：/market/books sz=5 采样 24h 的中位/P99 点差（基点）
    spread_bps_med       double precision,
    spread_bps_p99       double precision,
    turnover_usd_24h     double precision,
    -- 成交额分层 A(>=50M) / B(5M~50M) / C(<5M)，预算与敞口阈值按层取
    liq_tier             text,
    depth_ratio          double precision,
    mark_vs_last_bps     double precision,
    mark_vs_candle_bps   double precision,
    exit_impact_bps      double precision,
    -- 衍生品
    funding_pctl_50      double precision,
    funding_pctl_95      double precision,
    oi_change_24h_pct    double precision,
    ls_ratio_pctl        double precision,
    -- 样本充足度与阈值来源：SELF(自身样本) / PEER(同类收缩) / GLOBAL(全市场兜底)
    sample_days          integer,
    threshold_source     text,
    insufficient         boolean     NOT NULL DEFAULT false,
    -- 合约规格（预算/最小张数换算用，随画像一起留档，避免与 okx_instrument 的刷新节奏打架）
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
COMMENT ON COLUMN okx_coin_profile.profile_version IS
    '该 inst_id 的画像版本号，从 1 递增；判定记录引用它，阈值变化不会污染历史结论';
COMMENT ON COLUMN okx_coin_profile.sigma_1h_pct IS
    '1H 对数收益样本标准差，百分数口径（1.2 = 1.2%）；0 或空表示样本不足/数据故障，禁止做概率折算';
COMMENT ON COLUMN okx_coin_profile.sigma_pctl_30d IS
    '当前 sigma 在过去 30 天同币自身样本中的分位（0~1）';
COMMENT ON COLUMN okx_coin_profile.vol_regime IS
    'COMPRESSING / NORMAL / EXPANDING / EXTREME，由 sigma 相对自身分位判定';
COMMENT ON COLUMN okx_coin_profile.liq_tier IS
    '成交额分层 A(>=50M USD/24h) / B(5M~50M) / C(<5M)，预算与敞口阈值按层取';
COMMENT ON COLUMN okx_coin_profile.threshold_source IS
    '阈值来源 SELF(自身 30d 样本充足) / PEER(同类收缩 50%) / GLOBAL(全市场兜底)；前端必须展示';
COMMENT ON COLUMN okx_coin_profile.insufficient IS
    '样本不足（上市 <7d 或有效样本 <200 根）：该币所有规则最高只能到 WATCH，永不判 CRITICAL';

CREATE TABLE IF NOT EXISTS okx_health_state (
    object_kind          text        NOT NULL,
    object_id            text        NOT NULL,
    rule                 text        NOT NULL,
    level                text        NOT NULL,
    prev_level           text,
    -- 连续命中轮数（持续性确认闸 G3：单轮最高 WATCH）
    confirmation_count   integer     NOT NULL DEFAULT 0,
    -- 该规则最后一次被评估到的轮次时间（用于 G2「未覆盖即告警」的差集计算）
    last_seen_at         timestamptz,
    -- 人工 pin：到点自动失效，防止 pin 被遗忘成永久静音
    pinned_until         timestamptz,
    pinned_by            text,
    -- 降级抑制：例如流动性恶化期间抑制 autoExit，但不改变判定本身
    suppressed_level     text,
    metric               jsonb       NOT NULL DEFAULT '{}'::jsonb,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (object_kind, object_id, rule)
);
CREATE INDEX IF NOT EXISTS idx_okx_health_state_level ON okx_health_state (level, updated_at DESC);

COMMENT ON TABLE okx_health_state IS
    '健康度跨轮状态机：每个 (对象, 规则) 一行，承载持续性确认计数、迟滞上一级与人工 pin';
COMMENT ON COLUMN okx_health_state.object_kind IS
    '对象类型：POSITION / BOT / COIN / ACCOUNT / SYSTEM';
COMMENT ON COLUMN okx_health_state.confirmation_count IS
    '连续命中轮数；首轮最高 WATCH，连续 3 轮升 WARN，再连续 3 轮才升 CRITICAL';
COMMENT ON COLUMN okx_health_state.pinned_until IS
    '人工 pin 到期时间；过期后规则恢复正常判级（默认 24h）';

CREATE TABLE IF NOT EXISTS okx_health_verdict (
    id                   bigserial PRIMARY KEY,
    checked_at           timestamptz NOT NULL DEFAULT now(),
    object_kind          text        NOT NULL,
    object_id            text        NOT NULL,
    rule                 text        NOT NULL,
    level                text        NOT NULL,
    blocking             boolean     NOT NULL DEFAULT false,
    -- 归一化距离：|mark-目标价| / mark / sigma1h，即「几倍 sigma」
    k_value              double precision,
    -- 折算的击穿概率 P = 2*Φ(-k)，H 小时窗口内
    p_value              double precision,
    profile_version      integer,
    bot_params_version   integer,
    data_quality         text,
    message              text,
    metric               jsonb       NOT NULL DEFAULT '{}'::jsonb,
    action_taken         text,
    -- 事后回填：告警发出后 1h/4h/24h 的实际结果（HIT = 风险真的发生了）
    outcome_1h           text,
    outcome_4h           text,
    outcome_24h          text,
    outcome_checked_at   timestamptz
);
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_object ON okx_health_verdict (object_kind, object_id, checked_at DESC);
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_rule ON okx_health_verdict (rule, checked_at DESC);
-- 回填任务只扫「已过观察窗但还没回填」的行
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_pending ON okx_health_verdict (checked_at) WHERE outcome_24h IS NULL;

COMMENT ON TABLE okx_health_verdict IS
    '健康度判定流水 + 事后回填：每条告警都能回答「后来风险发生了吗」，用于校准阈值与计算误报率';
COMMENT ON COLUMN okx_health_verdict.k_value IS
    '归一化距离 k = |mark - 目标价| / mark / (sigma1h)，k 越小越危险；与币种无关，可直接横向比较';
COMMENT ON COLUMN okx_health_verdict.p_value IS
    'H 小时窗口内被击穿的概率 P = 2*Φ(-k)，H 默认 4 小时';

-- okx_health_check 扩列：向后兼容（旧行 object_kind/blocking 取默认值）
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS object_kind text;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS object_id text;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS k_value double precision;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS blocking boolean NOT NULL DEFAULT false;
ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS confirmation_count integer NOT NULL DEFAULT 0;

-- 旧约束只允许 OK/WARN/FAIL；V3 的 UNKNOWN 表示「数据不可用，无法判断」，与 OK（判过、没问题）
-- 语义完全不同，必须是一等状态。先 DROP 再 ADD 保证幂等。
ALTER TABLE okx_health_check DROP CONSTRAINT IF EXISTS ck_okx_health_level;
ALTER TABLE okx_health_check
    ADD CONSTRAINT ck_okx_health_level CHECK (level IN ('OK', 'WARN', 'FAIL', 'UNKNOWN'));

CREATE INDEX IF NOT EXISTS idx_okx_health_object ON okx_health_check (object_kind, object_id, checked_at DESC);

COMMENT ON COLUMN okx_health_check.level IS
    'OK / WARN / FAIL / UNKNOWN；UNKNOWN 只能由「数据不可用」产生，不能由「算不出来」产生';
COMMENT ON COLUMN okx_health_check.blocking IS
    'true 才允许阻断下单；advisory 级结论 blocking=false，只提示不动交易';
COMMENT ON COLUMN okx_health_check.k_value IS
    '本条判定用的归一化距离（几倍 sigma），与币种无关，便于复盘阈值';
