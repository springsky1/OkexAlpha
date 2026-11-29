-- 018_dca_bot：OKX 合约马丁机器人（DCA bot）本地注册表
--
-- 背景：AutopilotService.placeRealOrders() 在 785 行拿到官方返回的 algoId，但只组装了内存 row
-- （instId/side/direction/algoId/investmentUsd/notionalUsd/sz/botParams），algoId 从不落库。
-- 后果：健康度无法回答「这个正在跑的机器人当初是按什么参数建的」「它是不是还在」，
-- DCA_PARAM_DRIFT / DCA_VANISHED / DCA_ORPHAN 三类规则全部无从判断。
--
-- params_snapshot 存建仓时刻的完整参数（side/leverage/maxSafetyOrds/pxSteps/pxStepsMult/volMult/
-- tpPct/slPct/initOrdAmt/safetyOrdAmt/minSz/ctVal/investmentUsd/notionalUsd），而不是只存 algoId：
-- 机器人运行中参数不会变，但「本地以为的参数」与「交易所实际的参数」必须能比对，
-- 只有快照才能发现有人在网页上手工改过层数或止损。
--
-- params_version 每次快照变化递增；okx_health_verdict.bot_params_version 引用它，
-- 因此「按老参数判定得出的结论」不会在参数变更后被当成当前结论。
--
-- state 取自官方 ongoing-list 的 state 字段（running / stopping / pending_signal /
-- no_close_position / starting 等），本表只做镜像不做决策。
--
-- 幂等：CREATE TABLE IF NOT EXISTS + COMMENT，重复执行无副作用。

CREATE TABLE IF NOT EXISTS okx_dca_bot (
    algo_id              text        PRIMARY KEY,
    inst_id              text        NOT NULL,
    algo_ord_type        text        NOT NULL DEFAULT 'contract_dca',
    side                 text,
    state                text,
    state_since          timestamptz,
    -- 建仓时刻的完整参数快照（与 exchange 实际参数比对用）
    params_snapshot      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    params_version       integer     NOT NULL DEFAULT 1,
    investment_usd       double precision,
    notional_usd         double precision,
    -- 建仓时该币的画像版本，便于复盘「当时的小币判定是否合理」
    profile_version_at_create integer,
    -- 官方 createTime（毫秒），缺失时用首次发现时间兜底
    created_at_ms        bigint,
    discovered_at        timestamptz NOT NULL DEFAULT now(),
    last_seen_at         timestamptz,
    closed_at            timestamptz,
    stop_reason          text,
    -- CREATE = 本系统下单后落库；DISCOVERED = 对账时发现（网页手工建、历史遗留）
    source               text        NOT NULL DEFAULT 'CREATE'
);
CREATE INDEX IF NOT EXISTS idx_okx_dca_bot_inst ON okx_dca_bot (inst_id, state);
CREATE INDEX IF NOT EXISTS idx_okx_dca_bot_live ON okx_dca_bot (last_seen_at DESC) WHERE closed_at IS NULL;

COMMENT ON TABLE okx_dca_bot IS
    'OKX 合约马丁机器人本地注册表：algoId ↔ 建仓参数快照，是参数漂移与机器人消失对账的唯一依据';
COMMENT ON COLUMN okx_dca_bot.algo_id IS
    'OKX 返回的机器人 algoId，官方 ongoing/history/positions/sub-orders 全部以它为键';
COMMENT ON COLUMN okx_dca_bot.params_snapshot IS
    '建仓时刻提交给 OKX 的完整参数；与交易所实际参数不一致即 DCA_PARAM_DRIFT';
COMMENT ON COLUMN okx_dca_bot.params_version IS
    '参数快照版本号，每次快照更新递增；判定记录引用它避免旧结论被当成当前结论';
COMMENT ON COLUMN okx_dca_bot.state IS
    '官方 state 镜像：running / stopping / pending_signal / no_close_position / starting 等';
COMMENT ON COLUMN okx_dca_bot.source IS
    'CREATE = 本系统下单后落库；DISCOVERED = 对账时从交易所发现（网页手工建、历史遗留）';
