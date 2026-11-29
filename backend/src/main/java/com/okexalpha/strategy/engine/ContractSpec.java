package com.okexalpha.strategy.engine;

/**
 * 一个合约的下单规格（来自 OKX {@code /api/v5/public/instruments}，库内 okx_instrument / okx_min_order）。
 *
 * <p>两种合约的名义口径完全不同，必须显式区分（{@link #inverse()}）：</p>
 * <ul>
 *   <li><b>线性合约</b>（U 本位，{@code ctValCcy} 为币种，如 BTC-USDT-SWAP ctVal=0.01）：
 *       一张 = {@code ctVal} 个币，美元名义 = {@code ctVal × 价格}。</li>
 *   <li><b>反向合约</b>（币本位，{@code ctValCcy="USD"}，如 BTC-USD-SWAP ctVal=100）：
 *       一张 = {@code ctVal} 美元，美元名义恒等于 {@code ctVal}，与价格无关；一张对应的币数 = {@code ctVal / 价格}。</li>
 * </ul>
 *
 * <p>早期实现只有 (ctVal, lotSz, minSz) 三个字段，于是反向合约被当成线性合约算：
 * BTC-USD-SWAP 一张名义被算成 100 × 59000 = 590 万美元（真实 100 美元），
 * 15 个反向合约把 547 币批次峰值保证金从几千 U 抬到 122 万 U，{@code fitsAccount} 判据全线误杀。</p>
 *
 * @param ctVal   合约面值（线性 = 每张多少币；反向 = 每张多少美元）
 * @param lotSz   下单张数步长（必须是最小单位的整数倍）
 * @param minSz   单笔最小张数
 * @param inverse 是否反向（币本位）合约：{@code true} 时 ctVal 是美元而不是币
 */
public record ContractSpec(double ctVal, double lotSz, double minSz, boolean inverse) {

    /** 兼容旧调用点：默认按线性合约处理。 */
    public ContractSpec(double ctVal, double lotSz, double minSz) {
        this(ctVal, lotSz, minSz, false);
    }

    public boolean usable() {
        return ctVal > 0d && Double.isFinite(ctVal);
    }

    public double lot() {
        return lotSz > 0d && Double.isFinite(lotSz) ? lotSz : 1d;
    }

    public double minLots() {
        return minSz > 0d && Double.isFinite(minSz) ? Math.max(minSz, lot()) : lot();
    }

    /** 一张合约的美元名义价值：线性 {@code ctVal × 价格}；反向恒为 {@code ctVal}。 */
    public double perContractUsd(double px) {
        if (!usable()) {
            return 0d;
        }
        if (inverse) {
            return ctVal;
        }
        return px > 0d && Double.isFinite(px) ? ctVal * px : 0d;
    }

    /** 张数 → 币数量：线性 {@code 张数 × ctVal}；反向 {@code 张数 × ctVal / 价格}。 */
    public double coinQty(double contracts, double px) {
        if (!usable() || !(contracts > 0d) || !Double.isFinite(contracts)) {
            return 0d;
        }
        if (inverse) {
            return px > 0d && Double.isFinite(px) ? contracts * ctVal / px : 0d;
        }
        return contracts * ctVal;
    }

    /** 币数量 → 张数（{@link #coinQty(double, double)} 的逆运算）。 */
    public double contracts(double coinQty, double px) {
        if (!usable() || !(coinQty > 0d) || !Double.isFinite(coinQty)) {
            return 0d;
        }
        if (inverse) {
            return px > 0d && Double.isFinite(px) ? coinQty * px / ctVal : 0d;
        }
        return coinQty / ctVal;
    }
}
