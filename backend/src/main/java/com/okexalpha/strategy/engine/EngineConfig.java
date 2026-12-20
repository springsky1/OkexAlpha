package com.okexalpha.strategy.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次回放的执行假设（与 {@link StrategyParams} 的经济参数分开：这些是"怎么成交"，
 * 不是"策略长什么样"，因此不参与参数网格与签名）。
 *
 * @param fillMode               成交时点：NEXT_OPEN（默认）/ SIGNAL_CLOSE
 * @param entryRule              首仓入场规则
 * @param entryLookback          BREAKOUT 的回看根数
 * @param maintenanceMarginRate  维持保证金率兜底值（分档表未命中时用）
 * @param fundings               真实资金费结算序列（按时间升序）；空 = 用 params 的常量费率合成 8h 结算点
 * @param contract               合约规格（面值/最小变动张数/最小张数）；null = 不做取整（纯理论回放）
 * @param marginTiers            仓位档位表（按张数区间取 MMR）；空 = 全局用 maintenanceMarginRate
 * @param minLotOnly             只按平台最小张数开仓（每层都是 minSz 张，与真实单口径一致）；false = 按目标名义换算张数
 * @param layerStepMode          加仓触发口径：RECURSIVE（逐层递推，默认）/ BOT_LADDER（首层等差，
 *                               与 OKX 合约马丁机器人 contract_dca 及影子引擎同口径）
 * @param pxStepsMult            BOT_LADDER 的层距倍率；1 = 等距，缺省 1
 */
public record EngineConfig(
        FillMode fillMode,
        EntryRule entryRule,
        int entryLookback,
        double maintenanceMarginRate,
        List<FundingPoint> fundings,
        ContractSpec contract,
        List<MarginTier> marginTiers,
        boolean minLotOnly,
        LayerStepMode layerStepMode,
        double pxStepsMult) {

    public static final double DEFAULT_MMR = 0.005d;
    public static final int DEFAULT_LOOKBACK = 20;

    public EngineConfig {
        fillMode = fillMode == null ? FillMode.NEXT_OPEN : fillMode;
        entryRule = entryRule == null ? EntryRule.ALWAYS_IN : entryRule;
        entryLookback = entryLookback < 1 ? DEFAULT_LOOKBACK : entryLookback;
        maintenanceMarginRate = maintenanceMarginRate <= 0d || maintenanceMarginRate >= 1d
                ? DEFAULT_MMR
                : maintenanceMarginRate;
        fundings = fundings == null ? List.of() : List.copyOf(fundings);
        marginTiers = marginTiers == null ? List.of() : List.copyOf(marginTiers);
        layerStepMode = layerStepMode == null ? LayerStepMode.RECURSIVE : layerStepMode;
        pxStepsMult = pxStepsMult > 0d && Double.isFinite(pxStepsMult) ? pxStepsMult : 1d;
    }

    /** 兼容老调用点（无合约规格、无档位表、逐层递推）。 */
    public EngineConfig(FillMode fillMode, EntryRule entryRule, int entryLookback, double maintenanceMarginRate,
            List<FundingPoint> fundings) {
        this(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings,
                null, List.of(), false, LayerStepMode.RECURSIVE, 1d);
    }

    /** NEXT_OPEN + ALWAYS_IN + 0.5% MMR + 合成资金费：与旧实现的对照基线。 */
    public static EngineConfig standard() {
        return new EngineConfig(FillMode.NEXT_OPEN, EntryRule.ALWAYS_IN, DEFAULT_LOOKBACK, DEFAULT_MMR, List.of(),
                null, List.of(), false, LayerStepMode.RECURSIVE, 1d);
    }

    public EngineConfig withFillMode(FillMode mode) {
        return new EngineConfig(mode, entryRule, entryLookback, maintenanceMarginRate, fundings, contract, marginTiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    public EngineConfig withEntryRule(EntryRule rule) {
        return new EngineConfig(fillMode, rule, entryLookback, maintenanceMarginRate, fundings, contract, marginTiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    public EngineConfig withEntryLookback(int lookback) {
        return new EngineConfig(fillMode, entryRule, lookback, maintenanceMarginRate, fundings, contract, marginTiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    public EngineConfig withMaintenanceMarginRate(double mmr) {
        return new EngineConfig(fillMode, entryRule, entryLookback, mmr, fundings, contract, marginTiers, minLotOnly,
                layerStepMode, pxStepsMult);
    }

    public EngineConfig withFundings(List<FundingPoint> points) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, points, contract, marginTiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    public EngineConfig withContract(ContractSpec spec) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings, spec, marginTiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    public EngineConfig withMarginTiers(List<MarginTier> tiers) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings, contract, tiers,
                minLotOnly, layerStepMode, pxStepsMult);
    }

    /** 只按平台最小张数开仓：与真实单（本就只开 minSz）同一口径。 */
    public EngineConfig withMinLotOnly(boolean only) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings, contract, marginTiers,
                only, layerStepMode, pxStepsMult);
    }

    /** 加仓触发口径：BOT_LADDER = 官方合约马丁机器人（首层等差），RECURSIVE = 本地策略的逐层递推。 */
    public EngineConfig withLayerStepMode(LayerStepMode mode) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings, contract, marginTiers,
                minLotOnly, mode, pxStepsMult);
    }

    /** OKX contract-DCA 层距倍率：1 为等距，其他正数按等比层距累计。 */
    public EngineConfig withPxStepsMult(double multiplier) {
        return new EngineConfig(fillMode, entryRule, entryLookback, maintenanceMarginRate, fundings, contract,
                marginTiers, minLotOnly, layerStepMode, multiplier);
    }

    /**
     * 按当前持仓张数取维持保证金率：命中档位表用该档 MMR，否则回退兜底值。
     *
     * <p>档位表来自 OKX {@code /api/v5/public/position-tiers}，同一合约的 MMR 随持仓变大而上升，
     * 用固定 0.5% 会把大仓位的强平价算得过于宽松（该爆仓的时候回测还在扛）。</p>
     */
    public double mmrFor(double contracts) {
        if (marginTiers.isEmpty() || !(contracts > 0d)) {
            return maintenanceMarginRate;
        }
        for (MarginTier tier : marginTiers) {
            if (tier.covers(contracts)) {
                return tier.mmr();
            }
        }
        // 超过最高档：用最高档的 MMR（不会因为"没档位"退回宽松值）
        return marginTiers.get(marginTiers.size() - 1).mmr();
    }

    /**
     * 合成 8h 结算点：从 {@code fromExclusive} 之后第一个 UTC 00/08/16 点开始，
     * 到 {@code toInclusive} 为止。只在没有真实费率数据时使用（结果页会标 funding_fallback）。
     */
    static List<FundingPoint> syntheticFundings(double ratePer8h, long fromExclusive, long toInclusive) {
        if (ratePer8h == 0d || toInclusive <= fromExclusive) {
            return List.of();
        }
        long interval = 8L * 3_600_000L;
        long first = (fromExclusive / interval + 1L) * interval;
        List<FundingPoint> points = new ArrayList<>();
        for (long ts = first; ts <= toInclusive; ts += interval) {
            points.add(new FundingPoint(ts, ratePer8h));
        }
        return points;
    }
}
