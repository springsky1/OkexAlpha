-- 019：健康度状态机补「回落计数」列。
--
-- 背景：防误杀需要迟滞——升级要连续多轮确认，回落也要连续多轮确认，否则风险在阈值附近来回抖动时，
-- 告警会以每分钟一次的频率闪烁，人很快就会把整个告警体系当成噪声关掉。
-- 升级计数用 confirmation_count（017 已有），回落计数需要单独一列：两者的语义相反，
-- 混用一个字段会让「连续 3 轮恶化」和「连续 2 轮缓解」互相清零。
--
-- 幂等：ADD COLUMN IF NOT EXISTS。

ALTER TABLE okx_health_state ADD COLUMN IF NOT EXISTS release_count integer NOT NULL DEFAULT 0;

COMMENT ON COLUMN okx_health_state.release_count IS
    '连续「判定已回落」的轮数；达到阈值才真正降低级别，用于迟滞防抖',
COMMENT ON COLUMN okx_health_state.confirmation_count IS
    '连续「命中」轮数：达到 3 轮升 WARN、6 轮才允许升 CRITICAL；出现 OK/UNKNOWN 即清零',
