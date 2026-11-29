package com.okexalpha.domain;

import java.time.OffsetDateTime;

/**
 * 按币画像（okx_coin_profile 一行）：健康度 V3 里所有「该币自己的阈值」的唯一来源。
 *
 * <p>为什么需要它：旧实现把 15% 强平距离、2% 止损距离、0.05% 资金费这些数字写死在代码里。
 * BTC 的 1 小时波动约 0.45%，15% 等于 33 个 sigma，永不报警；小币 1 小时波动 3%，
 * 15% 只有 5 个 sigma，天天报警。**同一个常数对不同币种的含义完全不同**，
 * 所以阈值必须由该币自身的波动、流动性、样本量推导出来，而不是全市场共用一把尺。</p>
 *
 * <p>字段口径：所有百分比字段都是「百分数」（1.0 表示 1%），不是小数；bp 字段是基点。</p>
 *
 * @param instId              合约 ID，如 BTC-USDT-SWAP
 * @param profileVersion      该币的画像版本号，从 1 开始每次刷新 +1；判定流水里记下版本号，事后能复原「当时用的阈值」
 * @param computedAt          计算时刻
 * @param windowStartMs       样本窗口起点（毫秒）
 * @param windowEndMs         样本窗口终点（毫秒）
 * @param sigma1hPct          1 小时对数收益标准差（%）：距离归一化的分母，V3 的核心
 * @param sigmaPctl30d        当前 1h 波动在过去 30 天自身的分位（0~1），用于识别波动率状态切换
 * @param atrPct1m            1 分钟 ATR 占价格百分比（%），用于判断「一分钟能走多远」
 * @param jumpCount30d        30 天内 1 分钟收益超过 6 个 sigma 的根数（插针频率）
 * @param upDownAsym          上涨/下跌波动不对称度：>1 表示跌得比涨得凶（多头更危险）
 * @param volRegime           波动率状态：COMPRESSING / NORMAL / EXPANDING / EXTREME
 * @param er30m               30 分钟 Kaufman 效率比（0~1）：接近 1 是单边趋势，接近 0 是震荡
 * @param er4h                4 小时效率比：用于趋势加速因子（趋势越强，同样距离越容易被击穿）
 * @param maxAdverseBounce30d 30 天内最大的反向反弹幅度（%）：马丁加仓后最怕的那种回抽
 * @param rangeDurationP50Ms  横盘区间持续时长中位数（毫秒）：估计「多久会走出区间」
 * @param spreadBpsMed        盘口点差中位数（bp，24h 采样）：1bp = 0.01%
 * @param spreadBpsP99        盘口点差 P99（bp）：流动性骤降的判据
 * @param turnoverUsd24h      24 小时成交额（美元）：分层与深度比的分母
 * @param liqTier             流动性分层 A（≥5000 万美元）/ B（500 万 ~ 5000 万）/ C（<500 万）
 * @param depthRatio          前 5 档名义深度 ÷ 该币一分钟典型成交额；<0.3 视为薄盘
 * @param markVsLastBps       标记价相对最新成交价的偏离（bp）：数据一致性检查
 * @param markVsCandleBps     标记价相对 1m 收盘价的偏离（bp）：同上，但对照 K 线
 * @param exitImpactBps       按当前持仓规模估算的平仓冲击成本（bp）：决定「能不能安全退出」
 * @param fundingPctl50       资金费率中位数（90 天）
 * @param fundingPctl95       资金费率 P95（90 天）：只有超过它才算「资金费异常」
 * @param oiChange24hPct      24 小时持仓量变化（%）
 * @param lsRatioPctl         多空人数比在过去 90 天的分位（0~1）
 * @param sampleDays          有效样本天数
 * @param thresholdSource     阈值来源：SELF（自身样本充足）/ PEER（同类收缩）/ GLOBAL（全市场兜底）
 * @param insufficient        样本不足：为 true 时该币所有规则最高只能到 WATCH，永不判 CRITICAL
 * @param ctVal               一张合约的币数量（线性合约）
 * @param lotSz               下单张数步长
 * @param minSz               最小下单张数
 * @param minNotionalUsd      最小下单名义（美元）= minSz × 每张名义
 * @param maxLever            该币允许的最高杠杆
 * @param quality             画像质量：GOOD / PARTIAL / STALE
 * @param detailJson          明细 JSON（原始分位、采样次数等），便于复盘
 */
public record CoinProfile(
        String instId,
        int profileVersion,
        OffsetDateTime computedAt,
        Long windowStartMs,
        Long windowEndMs,
        Double sigma1hPct,
        Double sigmaPctl30d,
        Double atrPct1m,
        Integer jumpCount30d,
        Double upDownAsym,
        String volRegime,
        Double er30m,
        Double er4h,
        Double maxAdverseBounce30d,
        Long rangeDurationP50Ms,
        Double spreadBpsMed,
        Double spreadBpsP99,
        Double turnoverUsd24h,
        String liqTier,
        Double depthRatio,
        Double markVsLastBps,
        Double markVsCandleBps,
        Double exitImpactBps,
        Double fundingPctl50,
        Double fundingPctl95,
        Double oiChange24hPct,
        Double lsRatioPctl,
        Integer sampleDays,
        String thresholdSource,
        boolean insufficient,
        Double ctVal,
        Double lotSz,
        Double minSz,
        Double minNotionalUsd,
        Double maxLever,
        String quality,
        String detailJson) {

    public static final String TIER_A = "A";
    public static final String TIER_B = "B";
    public static final String TIER_C = "C";

    public static final String SOURCE_SELF = "SELF";
    public static final String SOURCE_PEER = "PEER";
    public static final String SOURCE_GLOBAL = "GLOBAL";

    public static final String VOL_COMPRESSING = "COMPRESSING";
    public static final String VOL_NORMAL = "NORMAL";
    public static final String VOL_EXPANDING = "EXPANDING";
    public static final String VOL_EXTREME = "EXTREME";
    public static final String VOL_UNKNOWN = "UNKNOWN";

    public static final String QUALITY_GOOD = "GOOD";
    public static final String QUALITY_PARTIAL = "PARTIAL";
    public static final String QUALITY_STALE = "STALE";

    /**
     * 落库分配版本号之后回填。
     *
     * <p>版本号由 INSERT ... RETURNING 在库里分配（MAX+1），不是应用层先查后插，
     * 因为「先查后插」在并发刷新同一币种时会撞主键。</p>
     */
    public CoinProfile withVersion(int version) {
        return new CoinProfile(instId, version, computedAt, windowStartMs, windowEndMs, sigma1hPct, sigmaPctl30d,
                atrPct1m, jumpCount30d, upDownAsym, volRegime, er30m, er4h, maxAdverseBounce30d, rangeDurationP50Ms,
                spreadBpsMed, spreadBpsP99, turnoverUsd24h, liqTier, depthRatio, markVsLastBps, markVsCandleBps,
                exitImpactBps, fundingPctl50, fundingPctl95, oiChange24hPct, lsRatioPctl, sampleDays, thresholdSource,
                insufficient, ctVal, lotSz, minSz, minNotionalUsd, maxLever, quality, detailJson);
    }

    /**
     * 同类收缩后重写波动率与来源。
     *
     * <p>只有样本不足的币会走这条路径：用「同流动性分层的其他币的中位波动」把自己的样本稀释一半。
     * 这是全流程里唯一一次跨币取值，而且只朝「更保守」的方向调。</p>
     */
    public CoinProfile withVolatility(Double newSigmaPct, String newSource, boolean newInsufficient, String newQuality) {
        return new CoinProfile(instId, profileVersion, computedAt, windowStartMs, windowEndMs, newSigmaPct,
                sigmaPctl30d, atrPct1m, jumpCount30d, upDownAsym, volRegime, er30m, er4h, maxAdverseBounce30d,
                rangeDurationP50Ms, spreadBpsMed, spreadBpsP99, turnoverUsd24h, liqTier, depthRatio, markVsLastBps,
                markVsCandleBps, exitImpactBps, fundingPctl50, fundingPctl95, oiChange24hPct, lsRatioPctl, sampleDays,
                newSource, newInsufficient, ctVal, lotSz, minSz, minNotionalUsd, maxLever, newQuality, detailJson);
    }

    /** 盘口统计与深度补齐（盘口这一组要么都有、要么都没有，所以一次改四个字段）。 */
    public CoinProfile withLiquidity(Double med, Double p99, Double newDepthRatio, Double newExitImpactBps) {
        return new CoinProfile(instId, profileVersion, computedAt, windowStartMs, windowEndMs, sigma1hPct,
                sigmaPctl30d, atrPct1m, jumpCount30d, upDownAsym, volRegime, er30m, er4h, maxAdverseBounce30d,
                rangeDurationP50Ms, med, p99, turnoverUsd24h, liqTier, newDepthRatio, markVsLastBps, markVsCandleBps,
                newExitImpactBps, fundingPctl50, fundingPctl95, oiChange24hPct, lsRatioPctl, sampleDays,
                thresholdSource, insufficient, ctVal, lotSz, minSz, minNotionalUsd, maxLever, quality, detailJson);
    }

    /**
     * 1 小时收益率标准差的小数形式（0.0045 = 0.45%）。
     *
     * <p>返回 0 表示「不可用」——上游 K 线全平或只有 1 根时标准差为 0，此时概率折算没有意义，
     * 调用方必须按 PARTIAL 处理并禁止 CRITICAL，而不是把 0 当成分母算出无穷大。</p>
     */
    public double sigma1hFrac() {
        if (sigma1hPct == null || !(sigma1hPct > 0d) || !Double.isFinite(sigma1hPct)) {
            return 0d;
        }
        return sigma1hPct / 100d;
    }

    /** 波动率是否可用于概率折算。 */
    public boolean sigmaUsable() {
        return sigma1hFrac() > 0d;
    }

    /**
     * 该币允许的单一标的敞口上限（占账户权益比例）。
     *
     * <p>分层不是「歧视小币」，而是承认流动性差异：A 层 10%、B 层 5%、C 层 2%。
     * 同样 5 万美元的仓位，在 BTC 上是几分钟就能无损退出的规模，在小币上可能直接砸穿盘口。</p>
     */
    public double coinExposureLimit() {
        if (TIER_A.equals(liqTier)) {
            return 0.10d;
        }
        if (TIER_B.equals(liqTier)) {
            return 0.05d;
        }
        return 0.02d;
    }

    /** 流动性是否薄到「不许新增、也不许急平」的程度。 */
    public boolean thinBook() {
        return depthRatio != null && depthRatio < 0.3d;
    }
}
