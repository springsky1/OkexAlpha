-- 025: okx_kline 压缩策略固化 + 保留期所需的两个时间索引
--
-- 背景（2026-12-02 取证）：okex_kline 是 103 GB / 49 chunk 的超表，其中 44 个冷块（>30 天）
-- 合计 98 GB 一直被当作 heap 存着——压缩策略 job 1000 自 2026-11-01 起 scheduled=false，
-- 而且 hypertable 上的 timescaledb.compress 也被人手工关掉过（db/ops/pause-compression.sql）。
-- 结果是每行按 ~262 B 的 hot 口径膨胀，而压缩后实测只需 ~58 B（A/B 实测 42 MB → 20 MB）。
--
-- 这个迁移只做三件幂等的事，不碰数据：
--   1) 重新打开 hypertable 的压缩设置（segmentby / orderby 沿用 005 定稿的调优口径）；
--   2) 把 policy job 重新排上日程（backlog 由运维脚本或下一次 policy 执行消化）；
--   3) 补两个时间索引，供 RetentionService 分批删除使用。
--
-- 为什么不在迁移里压历史 chunk：98 GB 的 compress_chunk 是单事务长任务，会在迁移窗口里
-- 长时间持有锁并写满 WAL；历史积压交给 db/ops/compress-backlog 脚本分批做，
-- 迁移只保证「以后不再回到未压缩状态」。
-- 1) 压缩设置（幂等：反复执行只是重设同样的值）
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'timescaledb') THEN
        RAISE NOTICE '025: timescaledb not installed, skip compression settings';
        RETURN;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM timescaledb_information.hypertables
         WHERE hypertable_schema = 'public' AND hypertable_name = 'okx_kline'
    ) THEN
        RAISE NOTICE '025: public.okx_kline is not a hypertable, skip compression settings';
        RETURN;
    END IF;

    -- 与 005 的实测结论一致：segmentby 用 inst_id 会把 chunk 切成几百个极窄 segment，
    -- 压缩后反而变大（42 MB → 更大）；改成 bar + kline_type 后 42 MB → 20 MB。
    EXECUTE 'ALTER TABLE public.okx_kline SET ('
        'timescaledb.compress = true, '
        'timescaledb.compress_segmentby = ''bar,kline_type'', '
        'timescaledb.compress_orderby = ''inst_id, ts_ms DESC'')';

    -- 迁移窗口里不重压（见文件头）；只确保策略重新上线。
    -- 老版本 TimescaleDB 没有 alter_job，包一层异常保护，让迁移在缺少该函数时也能通过。
    BEGIN
        PERFORM alter_job(1000, scheduled => true, schedule_interval => INTERVAL '1 day');
    EXCEPTION WHEN undefined_function OR undefined_object THEN
        RAISE NOTICE '025: alter_job unavailable or job 1000 missing, compression policy untouched';
    END;
END $$;
-- 2) 保留期删除的时间索引
-- okx_health_verdict 已有的 idx_..._pending 是 partial（WHERE outcome_24h IS NULL），
-- 而清理删的恰好是 outcome_24h IS NOT NULL 的行，那个索引帮不上；这里补一条普通的 checked_at。
CREATE INDEX IF NOT EXISTS idx_okx_health_verdict_time
    ON okx_health_verdict (checked_at);

-- okx_backfill_task 只在 (job_id, status) 上有索引，按 finished_at 范围删会全表扫；
-- 用 partial 索引只覆盖终态行，体积远小于全列索引。
CREATE INDEX IF NOT EXISTS idx_okx_task_finished
    ON okx_backfill_task (finished_at)
    WHERE status IN ('DONE', 'FAILED', 'SKIPPED');
