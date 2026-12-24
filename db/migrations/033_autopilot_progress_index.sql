-- 033: 回测进度字段命名对齐代码（refine_done/refine_total 已由 032 建立，这里补 031 已建字段的说明并建索引）
CREATE INDEX IF NOT EXISTS idx_okx_autopilot_run_status ON okx_autopilot_run (status, updated_at DESC);
