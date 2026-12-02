-- 026: 影子持仓的参数指纹（同一币同一方向的同参策略只留一份样本）
--
-- 为什么需要：影子账本的名额是按策略算的，但 50 个币 × 6 个策略会完全重叠成 300 笔 OPEN，
-- 其中 4 个策略参数逐字相同（实测 id 7/8/9/10 的 params 完全一致）。
-- 这让「策略之间比谁更好」彻底失效：同一段行情被记了 4 遍，样本不独立。
-- 指纹 = sha256(side|leverage|maxLayers|layerStepPct|layerScale|takeProfitPct|stopLossPct) 前 16 位，
-- 刻意不含资金与成本项：同一套进出逻辑换了权益额度仍然只有一份样本。
--
-- 列可为空：历史行（迁移前开的仓）没有指纹，去重只对新开仓生效，不回填、不改历史观测。
-- 索引按 (inst_id, side, param_fingerprint) 建，配合 status='OPEN' 的部分条件做去重查询。

ALTER TABLE okx_shadow_position ADD COLUMN IF NOT EXISTS param_fingerprint text;

CREATE INDEX IF NOT EXISTS idx_okx_shadow_pos_fingerprint
    ON okx_shadow_position (inst_id, side, param_fingerprint)
    WHERE status = 'OPEN';

COMMENT ON COLUMN okx_shadow_position.param_fingerprint IS
    '影子开仓时的策略参数指纹（sha256 前 16 位）；同 (inst_id, side, 指纹) 已有 OPEN 持仓时不再重复开仓，为空表示历史行不参与去重';