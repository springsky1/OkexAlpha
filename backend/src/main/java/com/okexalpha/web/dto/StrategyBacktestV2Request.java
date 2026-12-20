package com.okexalpha.web.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Request boundary for the V2 strategy backtest workbench. */
public final class StrategyBacktestV2Request {
    private final String preset;
    private final String instId;
    private final String side;
    private final Double firstEntryPrice;
    private final Double pxStepsPct;
    private final Double pxStepsMult;
    private final Integer safetyOrderCount;
    private final Double firstOrderQty;
    private final Double volumeMultiplier;
    private final Double lotSize;
    private final Double minQty;
    private final List<String> instIds;
    private final String bar;
    private final Long startMs;
    private final Long endMs;
    private final Integer coinLimit;
    private final Integer combos;
    private final Integer topN;
    private final Double marginUsd;
    private final Double accountCapitalUsd;
    private final Integer maxHoldHours;
    private final Double fundingPer8hPct;
    private final Long seed;
    private final String label;
    private final Long strategyId;
    private final Boolean minLotOnly;
    private final String bot;

    @JsonCreator
    public StrategyBacktestV2Request(
            @JsonProperty("preset") String preset,
            @JsonProperty("instId") String instId,
            @JsonProperty("side") String side,
            @JsonProperty("firstEntryPrice") Double firstEntryPrice,
            @JsonProperty("pxStepsPct") Double pxStepsPct,
            @JsonProperty("pxStepsMult") Double pxStepsMult,
            @JsonProperty("safetyOrderCount") Integer safetyOrderCount,
            @JsonProperty("firstOrderQty") Double firstOrderQty,
            @JsonProperty("volumeMultiplier") Double volumeMultiplier,
            @JsonProperty("lotSize") Double lotSize,
            @JsonProperty("minQty") Double minQty,
            @JsonProperty("instIds") List<String> instIds,
            @JsonProperty("bar") String bar,
            @JsonProperty("startMs") Long startMs,
            @JsonProperty("endMs") Long endMs,
            @JsonProperty("coinLimit") Integer coinLimit,
            @JsonProperty("combos") Integer combos,
            @JsonProperty("topN") Integer topN,
            @JsonProperty("marginUsd") Double marginUsd,
            @JsonProperty("accountCapitalUsd") Double accountCapitalUsd,
            @JsonProperty("maxHoldHours") Integer maxHoldHours,
            @JsonProperty("fundingPer8hPct") Double fundingPer8hPct,
            @JsonProperty("seed") Long seed,
            @JsonProperty("label") String label,
            @JsonProperty("strategyId") Long strategyId,
            @JsonProperty("minLotOnly") Boolean minLotOnly,
            @JsonProperty("bot") String bot) {
        this.preset = preset;
        this.instId = instId;
        this.side = side;
        this.firstEntryPrice = firstEntryPrice;
        this.pxStepsPct = pxStepsPct;
        this.pxStepsMult = pxStepsMult;
        this.safetyOrderCount = safetyOrderCount;
        this.firstOrderQty = firstOrderQty;
        this.volumeMultiplier = volumeMultiplier;
        this.lotSize = lotSize;
        this.minQty = minQty;
        this.instIds = instIds;
        this.bar = bar;
        this.startMs = startMs;
        this.endMs = endMs;
        this.coinLimit = coinLimit;
        this.combos = combos;
        this.topN = topN;
        this.marginUsd = marginUsd;
        this.accountCapitalUsd = accountCapitalUsd;
        this.maxHoldHours = maxHoldHours;
        this.fundingPer8hPct = fundingPer8hPct;
        this.seed = seed;
        this.label = label;
        this.strategyId = strategyId;
        this.minLotOnly = minLotOnly;
        this.bot = bot;
    }

    public String preset() { return preset; }
    public String instId() { return instId; }
    public String side() { return side; }
    public Double firstEntryPrice() { return firstEntryPrice; }
    public Double pxStepsPct() { return pxStepsPct; }
    public Double pxStepsMult() { return pxStepsMult; }
    public Integer safetyOrderCount() { return safetyOrderCount; }
    public Double firstOrderQty() { return firstOrderQty; }
    public Double volumeMultiplier() { return volumeMultiplier; }
    public Double lotSize() { return lotSize; }
    public Double minQty() { return minQty; }
    public List<String> instIds() { return instIds; }
    public String bar() { return bar; }
    public Long startMs() { return startMs; }
    public Long endMs() { return endMs; }
    public Integer coinLimit() { return coinLimit; }
    public Integer combos() { return combos; }
    public Integer topN() { return topN; }
    public Double marginUsd() { return marginUsd; }
    public Double accountCapitalUsd() { return accountCapitalUsd; }
    public Integer maxHoldHours() { return maxHoldHours; }
    public Double fundingPer8hPct() { return fundingPer8hPct; }
    public Long seed() { return seed; }
    public String label() { return label; }
    public Long strategyId() { return strategyId; }
    public Boolean minLotOnly() { return minLotOnly; }
    public String bot() { return bot; }
}
