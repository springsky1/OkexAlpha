-- 020：okx_health_check 补 p_value 列。
--
-- 背景：V3 的结论要能复盘「这条规则当时算出的击穿概率是多少」。k 值（几倍 sigma）回答
-- 「离得多远」，p 值回答「在 H 小时窗口内被击穿的概率是多少」，两者对同一距离在不同波动率
-- 的币上给出完全不同的可读含义，所以必须分开存，不能事后由 k 反推（H 和趋势因子都可能改）。
--
-- 017 已建 okx_health_verdict.p_value；okx_health_check 明细表当时漏了这一列，
-- 而 HealthRunService 每轮都会写它，所以补在这条新迁移里而不是改 017（改已应用的迁移
-- 只会触发 checksum 不一致告警，老库拿不到列）。
--
-- 幂等：ADD COLUMN IF NOT EXISTS。

ALTER TABLE okx_health_check ADD COLUMN IF NOT EXISTS p_value double precision;

COMMENT ON COLUMN okx_health_check.p_value IS
    'H 小时窗口内被击穿的概率 P = 2*Φ(-k)；没有概率语义的规则留空';
