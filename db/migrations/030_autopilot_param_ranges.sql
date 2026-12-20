-- 030_autopilot_param_ranges.sql
-- 自动寻优：自定义四维参数范围（杠杆 / 最大层数 / 层间距 / 金额倍率），JSON 存 ParamRanges；NULL = 沿用 preset 内置范围。
ALTER TABLE okx_autopilot_config ADD COLUMN IF NOT EXISTS param_ranges jsonb;
