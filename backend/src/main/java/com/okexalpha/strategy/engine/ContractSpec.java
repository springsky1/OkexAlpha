package com.okexalpha.strategy.engine;

/**
 * 一个合约的下单规格（来自 OKX {@code /api/v5/public/instruments}，库内 okx_instrument / okx_min_order）。
 *
 * @param ctVal 合约面值（线性合约 = 1 张代表多少个标的，如 BTC-USDT-SWAP 为 0.01）
 * @param lotSz 下单张数步长（必须是最小单位的整数倍）
 * @param minSz 单笔最小张数
 */
public record ContractSpec(double ctVal, double lotSz, double minSz) {

    public boolean usable() {
        return ctVal > 0d && Double.isFinite(ctVal);
    }

    public double lot() {
        return lotSz > 0d && Double.isFinite(lotSz) ? lotSz : 1d;
    }

    public double minLots() {
        return minSz > 0d && Double.isFinite(minSz) ? Math.max(minSz, lot()) : lot();
    }
}
