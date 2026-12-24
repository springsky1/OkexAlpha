-- 032: 寻优进度与结果分类
--
-- 回测批次新增精调阶段进度（粗筛已有 coin_done/combos_done）；寻优记录新增结构化结果、进度快照与更新时间。
-- 旧记录不改写历史事实：status/error 保留；运行时按关联回测动态还原 outcome（见 AutopilotService.outcomeOf）。

ALTER TABLE okx_backtest_run ADD COLUMN IF NOT EXISTS refine_done integer NOT NULL DEFAULT 0;
ALTER TABLE okx_backtest_run ADD COLUMN IF NOT EXISTS refine_total integer NOT NULL DEFAULT 0;

ALTER TABLE okx_autopilot_run ADD COLUMN IF NOT EXISTS outcome text;
ALTER TABLE okx_autopilot_run ADD COLUMN IF NOT EXISTS progress_percent integer NOT NULL DEFAULT 0;
ALTER TABLE okx_autopilot_run ADD COLUMN IF NOT EXISTS progress_stage text;
ALTER TABLE okx_autopilot_run ADD COLUMN IF NOT EXISTS progress_detail jsonb;
ALTER TABLE okx_autopilot_run ADD COLUMN IF NOT EXISTS updated_at timestamptz NOT NULL DEFAULT now();

COMMENT ON COLUMN okx_backtest_run.refine_done IS '精调阶段已完成 (topN × 币数) 的评估数';
COMMENT ON COLUMN okx_backtest_run.refine_total IS '精调阶段总评估数 (topN × 币数)';
COMMENT ON COLUMN okx_autopilot_run.outcome IS
    '结果分类：PROMOTED / NO_CANDIDATE / BLOCKED_BY_RISK / INTERRUPTED / ERROR / SKIPPED；旧行可空，按关联回测动态还原';
COMMENT ON COLUMN okx_autopilot_run.progress_percent IS '总体进度 0..100（多预设按预期回测批次数均分）';
COMMENT ON COLUMN okx_autopilot_run.progress_detail IS
    '进度快照：{stage, preset, presetIndex, presetCount, percent, etaSeconds, detail}';
