package com.okexalpha.service.strategy.screener;

/**
 * 筛选模块的常量与默认阈值。
 *
 * <p>原因码是这一模块对外的「词汇表」：落库的 reject_code、前端的抽屉分组、
 * 复盘时的排查口径都引用它，所以集中在这里而不是散在判断语句里。
 * 阈值同理——yml 可以覆盖，但必须有一个写得清楚的默认值兜底。</p>
 */
public final class ScreenerDefaults {

    private ScreenerDefaults() {
    }

    // ------------------------------------------------------------------ 原因码

    /** 不是 USDT 本位永续合约。 */
    public static final String REJECT_NOT_USDT_SWAP = "NOT_USDT_SWAP";
    /** 上市时间不足，样本不足以支撑 30 天画像。 */
    public static final String REJECT_TOO_YOUNG = "TOO_YOUNG";
    /** 杠杆上限过低，仓位摊不开。 */
    public static final String REJECT_LEVER_TOO_LOW = "LEVER_TOO_LOW";
    /** 没有画像：没有任何依据可打分。 */
    public static final String REJECT_NO_PROFILE = "NO_PROFILE";
    /** 画像自报样本不足。 */
    public static final String REJECT_PROFILE_INSUFFICIENT = "PROFILE_INSUFFICIENT";
    /** 画像太旧，已经不能代表当下。 */
    public static final String REJECT_PROFILE_STALE = "PROFILE_STALE";
    /** 流动性分档过低（只有 A/B 够格）。 */
    public static final String REJECT_TOO_ILLIQUID = "TOO_ILLIQUID";
    /** 中位点差过宽，一进一出就吃掉利润。 */
    public static final String REJECT_SPREAD_TOO_WIDE = "SPREAD_TOO_WIDE";
    /** 盘口太薄，开得进平不掉。 */
    public static final String REJECT_BOOK_TOO_THIN = "BOOK_TOO_THIN";
    /** 最小下单量缺失或不可用。 */
    public static final String REJECT_NOT_TRADABLE = "NOT_TRADABLE";
    /** 1H K 线覆盖率不足。 */
    public static final String REJECT_DATA_INSUFFICIENT = "DATA_INSUFFICIENT";

    // ------------------------------------------------------------------ 阈值默认值

    public static final int DEFAULT_MIN_LIST_DAYS = 180;
    public static final double DEFAULT_MIN_LEVER = 5d;
    public static final double DEFAULT_MAX_SPREAD_BPS = 8d;
    public static final double DEFAULT_MIN_DEPTH_RATIO = 0.3d;
    public static final double DEFAULT_MIN_COVERAGE_PCT = 98d;
    public static final int DEFAULT_MAX_PROFILE_AGE_MINUTES = 60;

    // ------------------------------------------------------------------ 权重默认值

    public static final double DEFAULT_W_TURNOVER = 0.35d;
    public static final double DEFAULT_W_SPREAD = -0.20d;
    public static final double DEFAULT_W_EXIT_IMPACT = -0.20d;
    public static final double DEFAULT_W_SIGMA = 0.15d;
    public static final double DEFAULT_W_BOUNCE = -0.10d;
}