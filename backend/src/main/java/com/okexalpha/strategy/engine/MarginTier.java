package com.okexalpha.strategy.engine;

/**
 * 仓位档位（OKX position-tiers 的一档）：按持仓张数区间给出维持保证金率。
 *
 * @param minContracts 区间下界（张，含）
 * @param maxContracts 区间上界（张，含）；<= 0 表示该档无上界（最后一档）
 * @param mmr          维持保证金率（小数，0.005 = 0.5%）
 */
public record MarginTier(double minContracts, double maxContracts, double mmr) {

    public boolean covers(double contracts) {
        if (contracts < minContracts) {
            return false;
        }
        return maxContracts <= 0d || contracts <= maxContracts;
    }
}
