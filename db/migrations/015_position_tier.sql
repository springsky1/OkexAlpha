-- 015_position_tier：OKX 仓位档位（position-tiers）→ 维持保证金率 MMR
--
-- 数据源：GET /api/v5/public/position-tiers?instType=SWAP&instFamily=BTC-USDT&tdMode=cross
-- 2026-11-19 实测响应：data 是「每档一行」的扁平数组，每行字段为
--   instFamily / instId / uly / tier（1 起的档号）/ minSz / maxSz / mmr / imr / maxLever
--   / baseMaxLoan / quoteMaxLoan / optMgnFactor
-- 一个 inst_family（如 BTC-USDT）一次拿回整套档位（BTC 10 档、DOGE 93 档），刷新时整族替换。
--
-- 读这张表最容易搞错的两点，先写在这里省一次翻文档：
--   * mmr / imr 是小数，不是百分数：mmr = 0.005 表示 0.5% 的维持保证金率，imr = 0.01 表示 1% 的初始保证金率；
--   * min_sz / max_sz 的单位是「张」（合约张数），不是币、也不是美元；要换算名义价值得乘
--     okx_min_order.notional_per_contract_usd（或 okx_instrument.ct_val × 价格）。
--
-- 档位区间是左闭右闭的：tier N 覆盖 [min_sz, max_sz]，下一档的 min_sz = 上一档 max_sz + 0.01
-- （OKX 就是这么给的，区间之间留 0.01 的缝）。max_sz 为空即该档没有上限（部分品种最后一档返回空串）。
--
-- 幂等：主键 (inst_family, tier_no)，刷新时「先删该族再批量插」，重复刷新不会堆历史档位；
-- tier_no 取上游 tier 字段，缺省时按 min_sz 升序补号。inst_type 目前只写 SWAP。

CREATE TABLE IF NOT EXISTS okx_position_tier (
    inst_family  text        NOT NULL,
    inst_type    text        NOT NULL,
    tier_no      integer     NOT NULL,
    min_sz       numeric,
    max_sz       numeric,
    mmr          numeric,
    imr          numeric,
    max_lever    numeric,
    refreshed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (inst_family, tier_no)
);

COMMENT ON TABLE okx_position_tier IS
    'OKX 仓位档位（/public/position-tiers）：每个 inst_family 一整套维持保证金率档位，刷新时整族替换';
COMMENT ON COLUMN okx_position_tier.inst_family IS
    '品种族（如 BTC-USDT），来自请求参数 instFamily，不是合约 instId';
COMMENT ON COLUMN okx_position_tier.inst_type IS
    '合约类型，当前只落 SWAP';
COMMENT ON COLUMN okx_position_tier.tier_no IS
    '档号，从 1 起（上游 tier 字段；没有时按 min_sz 升序补号）';
COMMENT ON COLUMN okx_position_tier.min_sz IS
    '该档最小张数，单位是「张」（不是币、不是美元）';
COMMENT ON COLUMN okx_position_tier.max_sz IS
    '该档最大张数，单位是「张」；NULL = 无上限';
COMMENT ON COLUMN okx_position_tier.mmr IS
    '维持保证金率，小数：0.005 = 0.5%';
COMMENT ON COLUMN okx_position_tier.imr IS
    '初始保证金率，小数：0.01 = 1%';
COMMENT ON COLUMN okx_position_tier.max_lever IS
    '该档最大杠杆（如 100、66.66），仅作参考，不参与保证金计算';
COMMENT ON COLUMN okx_position_tier.refreshed_at IS
    '本族最近一次整族刷新的时间（同一族所有档位共用一个时刻）';
