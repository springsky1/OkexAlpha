-- 024: 让 schema.sql 与 023 迁移等价（老库已经跑过 023，只需补 schema.sql 漏掉的部分）
--
-- 为什么需要这一条：023 建了三张筛选表，但 db/schema.sql（okx.db.auto-init=true 时的建表入口）
-- 没有同步加进去。两类部署因此分叉：跑迁移的新库有表，只跑 auto-init 的库没有。
-- 迁移脚本一旦发布就不能改内容（SchemaMigrationRunner 按内容算校验和，改了就报校验和不符），
-- 所以把「补 schema.sql」这件事落成一条显式的、幂等的同步迁移，两类部署走完都一致。
--
-- 下面的 DDL 与 db/schema.sql 里同名表必须逐字等价；改一处就必须同时改另一处。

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