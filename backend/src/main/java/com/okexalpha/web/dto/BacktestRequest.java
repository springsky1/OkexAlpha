package com.okexalpha.web.dto;

import com.okexalpha.strategy.engine.ParamRanges;

import java.util.List;

/**
 * 回测提交体。
 *
 * @param instIds          标的；缺省 = 库内 live SWAP 前 coinLimit 个
 * @param bar              K 线周期，缺省 1m
 * @param startMs          窗口起点（含），缺省 = endMs − 90 天
 * @param endMs            窗口终点（含），缺省 = 现在
 * @param coinLimit        币数上限（仅 instIds 为空时生效），1~600，缺省 12
 * @param combos           抽样组合数；缺省用 server 的 default-sample-size
 * @param topN             精算前 N 名，1~20，缺省 5
 * @param marginUsd        每币首层保证金，缺省 capital-per-coin-usd 或 100
 * @param accountCapitalUsd 账户权益（加仓闸门与回撤分母），缺省 = margin × 8 × 币数
 * @param maxHoldHours     单笔最长持仓小时，1~720，缺省 48
 * @param fundingPer8hPct  资金费率（缺真实结算序列时的合成值），缺省 0.01
 * @param seed             抽样随机种子，缺省 20261101
 * @param label            批次标签
 * @param strategyId       只回测某个策略（可选）
 * @param ranges           参数范围（缺省 = 内置 648 组网格）
 * @param minLotOnly       每层只开平台最小张数（与真实单口径一致；缺省 false = 按保证金 × 杠杆换算张数）
 * @param bot              策略形态：{@code LOCAL}（缺省，本地马丁回放）/ {@code CONTRACT_DCA}
 *                         （OKX 合约马丁机器人：加仓按首层等差、每层只开平台最小张数）
 * @param pxStepsMult      OKX 合约马丁层距倍率；1 = 等距，缺省 1
 */
public record BacktestRequest(
        List<String> instIds,
        String bar,
        Long startMs,
        Long endMs,
        Integer coinLimit,
        Integer combos,
        Integer topN,
        Double marginUsd,
        Double accountCapitalUsd,
        Integer maxHoldHours,
        Double fundingPer8hPct,
        Long seed,
        String label,
        Long strategyId,
        ParamRanges ranges,
        Boolean minLotOnly,
        String bot,
        Double pxStepsMult) {

    /** 兼容所有未带 V2 层距倍率的既有调用点。 */
    public BacktestRequest(List<String> instIds, String bar, Long startMs, Long endMs, Integer coinLimit,
            Integer combos, Integer topN, Double marginUsd, Double accountCapitalUsd, Integer maxHoldHours,
            Double fundingPer8hPct, Long seed, String label, Long strategyId, ParamRanges ranges,
            Boolean minLotOnly, String bot) {
        this(instIds, bar, startMs, endMs, coinLimit, combos, topN, marginUsd, accountCapitalUsd, maxHoldHours,
                fundingPer8hPct, seed, label, strategyId, ranges, minLotOnly, bot, 1d);
    }
}
