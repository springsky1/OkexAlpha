package com.okexalpha.strategy.engine;

/**
 * 合约乘数换算：把「合约张数（sz）」与「币数量（qty）」「美元名义」显式互转。
 *
 * <p>OKX 永续有两套完全不同的名义口径，混用会让账本差几个数量级：</p>
 * <ul>
 *   <li><b>线性合约</b>（USDT 本位，{@code ctValCcy} 为币，如 BTC-USDT-SWAP ctVal=0.01）：
 *       一张 = {@code ctVal} 个币，名义 = {@code ctVal × 价格}，币数量 = {@code 张数 × ctVal}。</li>
 *   <li><b>反向合约</b>（币本位，{@code ctValCcy="USD"}，如 BTC-USD-SWAP ctVal=100）：
 *       一张 = {@code ctVal} 美元，名义恒为 {@code ctVal}，币数量 = {@code 张数 × ctVal / 价格}。</li>
 * </ul>
 *
 * <p>口径约定：所有落库的 {@code okx_shadow_position.sz / okx_shadow_order.sz} 都是<b>张数</b>，
 * 与交易所 API 一致；凡是要进入 ShadowMath 的量，必须先用 {@link #coinQty} 换算成币数量。</p>
 */
public final class ShadowSizing {

    /** 名义金额一致性容差：1 USD 或名义的 1%（取大者）。 */
    private static final double NOTIONAL_TOLERANCE_USD = 1d;
    private static final double NOTIONAL_TOLERANCE_RATIO = 0.01d;

    private ShadowSizing() {
    }

    /**
     * 历史遗留常量：回测与 autopilot 的「每币首层保证金」预算口径（不是平台下限）。
     *
     * <p>2026-12-05 实测推翻了这个值曾代表的「平台最小首单」结论：官方对 initOrdAmt 没有全局门槛，
     * TRUMP-USDT-SWAP 用 0.04U 就能建仓。真实建仓的下限见 {@link #dcaInitMarginUsd}。
     * 这里保留常量只是因为回测/预算推导需要「每币至少分到多少保证金」这个经济假设，
     * 与 {@code contract_dca} 的下单校验无关。</p>
     */
    public static final double MIN_DCA_INIT_MARGIN_USD = 2d;

    /**
     * 官方合约马丁首单保证金相对「一张最小张数保证金」的倍数。
     *
     * <p>2026-12-05 用 {@code create-raw} 逐档二分实测（每笔真实建仓后立即 stop）：
     * ASTS lev3 最小保证金 0.0922U，0.13 被拒 / 0.14 通过；BILL 0.1122U，0.12 拒 / 0.17 通；
     * ARX 0.4987U，0.50 拒 / 0.75 通；TRUMP 0.0243U，0.04 通。全部落在
     * {@code ceil2(1.5 × 最小保证金)} 上（1.5 是下限，向上取整到分才是实际门槛）。</p>
     */
    public static final double DCA_INIT_MARGIN_MULTIPLE = 1.5d;

    /** 向上取整到 0.01，避免 0.1383 被四舍五入成 0.14 之外的值。 */
    private static double ceil2(double value) {
        return Math.ceil(value * 100d - 1e-9) / 100d;
    }

    /**
     * 官方合约马丁的**真实**首单保证金下限。
     *
     * <p>公式：{@code ceil2(1.5 × minSz × 每张名义 / 杠杆)}。杠杆越高金额越低
     * （同一 ASTS：lev3 需 0.14U、lev5 需 0.09U、lev10 需 0.05U），这也反过来证明
     * 它不是固定门槛，而是由「最小张数 ÷ 杠杆」推出来的。</p>
     *
     * @param perContractUsd 一张合约的美元名义（线性 = ctVal × px）
     * @param minSz          最小张数
     * @param leverage       杠杆
     * @return 首单保证金（USDT），入参不可用时返回 0（调用方跳过）
     */
    public static double dcaInitMarginUsd(double perContractUsd, double minSz, int leverage) {
        if (!(perContractUsd > 0d) || !(minSz > 0d) || !Double.isFinite(perContractUsd)) {
            return 0d;
        }
        double minMargin = perContractUsd * minSz / Math.max(1, leverage);
        double floor = ceil2(DCA_INIT_MARGIN_MULTIPLE * minMargin);
        return Math.max(0.01d, floor);
    }

    /**
     * 官方合约马丁的**真实**加仓单保证金下限。
     *
     * <p>公式：{@code ceil2(首单 × (1 + 加仓层数 × 层距))}。加仓单必须覆盖到最后一层加仓的价格跨度，
     * 否则官方直接拒（sCode=1 且 sMsg 为空串）。实测 ASTS 层距 3.17%、5 层：
     * 0.14 × 1.1585 = 0.162 → 0.17 通过、0.16 被拒；层距改成 10% 时 0.21 通过、0.19 被拒。</p>
     *
     * @param initMarginUsd 首单保证金（USDT）
     * @param maxSafetyOrds 最大加仓次数
     * @param pxSteps       层距（价格百分比的小数，0.0317 = 3.17%）
     * @return 加仓单保证金（USDT），入参不可用时返回 0
     */
    public static double dcaSafetyMarginUsd(double initMarginUsd, int maxSafetyOrds, double pxSteps) {
        if (!(initMarginUsd > 0d) || !Double.isFinite(initMarginUsd)) {
            return 0d;
        }
        double span = Math.max(0, maxSafetyOrds) * Math.max(0d, pxSteps);
        return Math.max(0.01d, ceil2(initMarginUsd * (1d + span)));
    }

    /** 反向（币本位）合约：{@code ctValCcy="USD"}，ctVal 本身就是美元名义。 */
    public static boolean isInverse(String ctValCcy) {
        return "USD".equalsIgnoreCase(ctValCcy);
    }

    /**
     * 取合约乘数：优先 okx_min_order.ct_val；缺失时用快照名义 / 快照价反推。
     *
     * @return ctVal > 0；信息不足时返回 0（调用方必须跳过，不能把张数当币数用）
     */
    public static double ctValue(Double ctVal, Double notionalPerContractUsd, Double refPx) {
        return ctValue(ctVal, notionalPerContractUsd, refPx, false);
    }

    /**
     * 取合约乘数（区分反向合约）。
     *
     * <p>反向合约的 ctVal 本身是美元，{@code notionalPerContractUsd / refPx} 得到的是「一张对应多少币」，
     * 不是乘数——所以反向合约<b>只能</b>用库里真实的 ct_val，缺失时返回 0 让调用方跳过。</p>
     */
    public static double ctValue(Double ctVal, Double notionalPerContractUsd, Double refPx, boolean inverse) {
        if (ctVal != null && ctVal > 0d && Double.isFinite(ctVal)) {
            return ctVal;
        }
        if (inverse) {
            return 0d;
        }
        if (notionalPerContractUsd != null && notionalPerContractUsd > 0d
                && refPx != null && refPx > 0d && Double.isFinite(refPx)) {
            double derived = notionalPerContractUsd / refPx;
            return Double.isFinite(derived) && derived > 0d ? derived : 0d;
        }
        return 0d;
    }

    /**
     * 按「保证金 → 张数」换算：保证金 × 杠杆 = 目标名义，向上取整到最小变动张数，且不少于 {@code minContracts}。
     *
     * @return 张数；入参不可用时返回 0（调用方跳过，不要拿 0 张去记账）
     */
    public static double contractsForMargin(double marginUsd, double perContractUsd, int leverage, double lotSz,
            double minContracts) {
        if (!(marginUsd > 0d) || !(perContractUsd > 0d) || !Double.isFinite(marginUsd)
                || !Double.isFinite(perContractUsd)) {
            return 0d;
        }
        double lot = lotSz > 0d ? lotSz : 1d;
        double targetNotional = marginUsd * Math.max(1, leverage);
        double raw = targetNotional / perContractUsd;
        double contracts = Math.ceil(raw / lot - 1e-9) * lot;
        double floor = minContracts > 0d ? minContracts : lot;
        return Math.max(floor, contracts);
    }

    /**
     * 机器人口径的首单保证金：平台下限 {@link #MIN_DCA_INIT_MARGIN_USD} 与「至少开得出最小张数所需的保证金」
     * 取大者（价格高的币，2U 可能连 1 张都开不出来）。
     */
    public static double initMarginUsd(double perContractUsd, double minContracts, int leverage) {
        if (!(perContractUsd > 0d) || !(minContracts > 0d) || !Double.isFinite(perContractUsd)) {
            return MIN_DCA_INIT_MARGIN_USD;
        }
        double minMargin = perContractUsd * minContracts / Math.max(1, leverage);
        return Math.max(MIN_DCA_INIT_MARGIN_USD, minMargin);
    }

    /** 线性合约一张的美元名义价值（按实时价，不用快照里的旧价）。 */
    public static double perContractUsd(double ctVal, double px) {
        return perContractUsd(ctVal, px, false);
    }

    /** 一张合约的美元名义价值：线性 {@code ctVal × px}；反向恒为 {@code ctVal}。 */
    public static double perContractUsd(double ctVal, double px, boolean inverse) {
        if (!(ctVal > 0d) || !Double.isFinite(ctVal)) {
            return 0d;
        }
        if (inverse) {
            return ctVal;
        }
        if (!(px > 0d) || !Double.isFinite(px)) {
            return 0d;
        }
        return ctVal * px;
    }

    /** 线性合约：张数 → 币数量。 */
    public static double coinQty(double contracts, double ctVal) {
        if (!(contracts > 0d) || !(ctVal > 0d)) {
            return 0d;
        }
        return contracts * ctVal;
    }

    /** 张数 → 币数量：线性 {@code contracts × ctVal}；反向 {@code contracts × ctVal / px}。 */
    public static double coinQty(double contracts, double ctVal, double px, boolean inverse) {
        if (!(contracts > 0d) || !(ctVal > 0d) || !Double.isFinite(contracts)) {
            return 0d;
        }
        if (inverse) {
            return px > 0d && Double.isFinite(px) ? contracts * ctVal / px : 0d;
        }
        return contracts * ctVal;
    }

    /** 线性合约：币数量 → 张数。 */
    public static double contracts(double coinQty, double ctVal) {
        if (!(coinQty > 0d) || !(ctVal > 0d)) {
            return 0d;
        }
        return coinQty / ctVal;
    }

    /** 币数量 → 张数：线性 {@code coinQty / ctVal}；反向 {@code coinQty × px / ctVal}。 */
    public static double contracts(double coinQty, double ctVal, double px, boolean inverse) {
        if (!(coinQty > 0d) || !(ctVal > 0d) || !Double.isFinite(coinQty)) {
            return 0d;
        }
        if (inverse) {
            return px > 0d && Double.isFinite(px) ? coinQty * px / ctVal : 0d;
        }
        return coinQty / ctVal;
    }

    /**
     * 目标名义 → 张数，按 lotSz 向上取整并保证至少一个 lot（线性合约口径）。
     *
     * @param lotSz 最小变动张数，null/0/非法时按 1 处理
     */
    public static double contractsForNotional(double notionalUsd, double ctVal, double px, double lotSz) {
        return contractsForNotional(notionalUsd, ctVal, px, lotSz, false);
    }

    /** 目标名义 → 张数（区分反向合约：每张名义恒为 ctVal）。 */
    public static double contractsForNotional(double notionalUsd, double ctVal, double px, double lotSz,
            boolean inverse) {
        double perContract = perContractUsd(ctVal, px, inverse);
        if (!(notionalUsd > 0d) || !(perContract > 0d)) {
            return 0d;
        }
        double lot = lotSz > 0d && Double.isFinite(lotSz) ? lotSz : 1d;
        double raw = notionalUsd / perContract;
        double lots = Math.ceil(raw / lot);
        if (lots < 1d) {
            lots = 1d;
        }
        return lots * lot;
    }

    /**
     * 开仓张数：`minLotOnly` 时只开平台最小张数（保证金 = 该 1 张名义 ÷ 杠杆），否则按目标名义放大。
     *
     * <p>为什么要有"最小张数"模式：账户只有几百 U 时，按"每币 100U 保证金"下单会被共享账户闸门
     * 全部拒掉；改成"每笔只开 1 张"后，影子与真实两侧的名义天然对齐（真实单本来就只开 minSz），
     * 一致性比对才有意义。</p>
     */
    public static double openContracts(double minSz, double targetNotionalUsd, double ctVal, double px, double lotSz,
            boolean minLotOnly) {
        return openContracts(minSz, targetNotionalUsd, ctVal, px, lotSz, minLotOnly, false);
    }

    /** 开仓张数（区分反向合约）。 */
    public static double openContracts(double minSz, double targetNotionalUsd, double ctVal, double px, double lotSz,
            boolean minLotOnly, boolean inverse) {
        if (!(minSz > 0d) || !Double.isFinite(minSz)) {
            return 0d;
        }
        if (minLotOnly) {
            return minSz;
        }
        double perContract = perContractUsd(ctVal, px, inverse);
        if (!(perContract > 0d)) {
            return 0d;
        }
        if (!(targetNotionalUsd > 0d) || targetNotionalUsd <= perContract * minSz) {
            return minSz;
        }
        double sized = contractsForNotional(targetNotionalUsd, ctVal, px, lotSz, inverse);
        return sized > 0d ? Math.max(minSz, sized) : minSz;
    }

    /**
     * 不变量校验：名义金额必须约等于 张数 × ctVal × 价格（线性）。
     *
     * <p>用于识别历史污染行（sz 里混进了币数量）以及任何口径漂移；没有乘数信息时不判断。</p>
     */
    public static boolean notionalConsistent(double notionalUsd, double contracts, double ctVal, double px) {
        return notionalConsistent(notionalUsd, contracts, ctVal, px, false);
    }

    /** 不变量校验（区分反向合约：期望名义 = 张数 × ctVal）。 */
    public static boolean notionalConsistent(double notionalUsd, double contracts, double ctVal, double px,
            boolean inverse) {
        if (!(ctVal > 0d) || !(contracts > 0d)) {
            return true;
        }
        if (!inverse && !(px > 0d)) {
            return true;
        }
        double expected = contracts * perContractUsd(ctVal, px, inverse);
        double tolerance = Math.max(NOTIONAL_TOLERANCE_USD, Math.abs(notionalUsd) * NOTIONAL_TOLERANCE_RATIO);
        return Math.abs(expected - notionalUsd) <= tolerance;
    }
}
