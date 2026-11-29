-- 016_autopilot_preset：自动寻优的「参数范围预设」选择
--
-- 背景：自动寻优此前固定用 AutopilotService.defaultRanges()（2880 组展开 5040 抽样）。
-- 现在页面可以选择按哪个预设范围遍历：default / conservative / balanced / aggressive /
-- okx_dca（OKX 合约马丁机器人页面口径）/ all（全部逐一遍历）。
--
-- preset 存 key 而不是区间 JSON：区间是代码里的常量（ParamPresets），改常量即对全站生效，
-- 数据库里再存一份快照会出现「页面显示均衡、实际跑的是旧区间」的两套真相。
--
-- 幂等：ADD COLUMN IF NOT EXISTS + 回填 NULL，重复执行无副作用。

ALTER TABLE okx_autopilot_config
    ADD COLUMN IF NOT EXISTS preset text DEFAULT 'default';

UPDATE okx_autopilot_config SET preset = 'default' WHERE preset IS NULL;
