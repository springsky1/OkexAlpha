package com.okexalpha.strategy.engine;

import java.util.List;

/**
 * 回测参数范围预设：给前端 chips 与后端校验共用的一份目录。
 *
 * <p>每个预设只描述 6 个寻优维度的范围，其余参数（保证金、持仓时长、费率、滑点）仍由提交表单决定。
 * 组合数由维度精确计算得出（{@link ParamRanges#combos()}）。组合数已不设业务上限（
 * {@code strategy.backtest.max-combos: 0}）：提交时会按 requested/default-sample-size 抽样，
 * 只有网格展开护栏 {@link ParamRanges#DEFAULT_EXPAND_LIMIT} 会截断，并在 requestJson 里标记
 * {@code rangeTruncated=true}，不会静默少算。</p>
 */
public record ParamPresets(String key, String label, String note, ParamRanges ranges, int combos, BotMode bot) {

    /** 保守：小杠杆、少层、窄止盈止损，组合数最少，适合先跑一遍看稳定性。 */
    public static ParamPresets conservative() {
        ParamRanges ranges = new ParamRanges(
                new ParamRanges.Range(3d, 5d, 1d),
                new ParamRanges.Range(3d, 5d, 1d),
                new ParamRanges.Range(1.5d, 2.5d, 0.5d),
                new ParamRanges.Range(1.0d, 1.0d, 0.5d),
                new ParamRanges.Range(1.0d, 2.0d, 0.5d),
                new ParamRanges.Range(15d, 25d, 5d),
                List.of());
        return of("conservative", "保守", "小杠杆与少层数、窄止盈止损，优先看策略稳不稳，组合数最少。", ranges);
    }

    /** 均衡：杠杆 3-10、加仓间隔 1.5%-5%，覆盖面明显更宽，组合数会超过默认上限。 */
    public static ParamPresets balanced() {
        ParamRanges ranges = new ParamRanges(
                new ParamRanges.Range(3d, 10d, 1d),
                new ParamRanges.Range(3d, 5d, 1d),
                new ParamRanges.Range(1.5d, 5.0d, 0.5d),
                new ParamRanges.Range(1.0d, 1.5d, 0.5d),
                new ParamRanges.Range(1.0d, 3.0d, 0.5d),
                new ParamRanges.Range(15d, 30d, 5d),
                List.of());
        return of("balanced", "均衡", "杠杆与加仓间隔铺开，兼顾稳定性与收益弹性；组合数较多，按 combos 抽样（不设上限）。", ranges);
    }

    /** 激进：高杠杆、深层加仓、宽止盈，只在能承受大幅回撤时使用。 */
    public static ParamPresets aggressive() {
        ParamRanges ranges = new ParamRanges(
                new ParamRanges.Range(5d, 10d, 1d),
                new ParamRanges.Range(5d, 8d, 1d),
                new ParamRanges.Range(2.5d, 4.0d, 0.5d),
                new ParamRanges.Range(1.5d, 1.5d, 0.5d),
                new ParamRanges.Range(2.0d, 4.0d, 0.5d),
                new ParamRanges.Range(20d, 30d, 5d),
                List.of());
        return of("aggressive", "激进", "高杠杆、深层加仓与宽止盈，追求收益弹性，回撤风险最大。", ranges);
    }

    /**
     * OKX App「合约马丁格尔」页面口径：跌多少加仓 0.1%~50%、单周期止盈目标 0.1%~1000%、
     * 最大自动加仓次数 0~100、杠杆 3~10x。
     *
     * <p>页面区间太宽，直接展开会既跑不完也跑不出结论（止盈 1000% 在 90 天窗口里几乎不可能触发，
     * 加仓次数 100 层的名义会指数爆炸），因此收敛到可回测窗口：加仓间距 1%~5%、止盈 0.5%~4%、
     * 层数 2~9 层（= 加仓 1~8 次）、止损 10%~30%。收敛只改「跑多少」，不改口径：本预设的
     * {@link #bot()} 是 {@link BotMode#CONTRACT_DCA}，回测时会自动走首层等差加仓 + 平台最小张数。</p>
     */
    public static ParamPresets okxDca() {
        ParamRanges ranges = new ParamRanges(
                new ParamRanges.Range(3d, 10d, 1d),
                new ParamRanges.Range(2d, 9d, 1d),
                new ParamRanges.Range(1.0d, 5.0d, 1.0d),
                new ParamRanges.Range(1.0d, 1.5d, 0.5d),
                new ParamRanges.Range(0.5d, 4.0d, 0.5d),
                new ParamRanges.Range(10d, 30d, 5d),
                List.of());
        return of("okx_dca", "OKX合约马丁",
                "按 OKX App 合约马丁格尔页面的参数区间收敛而来：跌多少加仓 / 单周期止盈 / 最大加仓次数；"
                        + "回测走真实机器人口径（首层等差加仓 + 每层平台最小张数）。",
                ranges, BotMode.CONTRACT_DCA);
    }

    /** 目录顺序即前端 chips 顺序：保守 → 均衡 → 激进 → OKX 合约马丁。 */
    public static List<ParamPresets> catalog() {
        return List.of(conservative(), balanced(), aggressive(), okxDca());
    }

    /** 按 key 查预设，未知 key 返回 null（请求里不认识的 key 由调用方决定忽略还是报错）。 */
    public static ParamPresets byKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        for (ParamPresets preset : catalog()) {
            if (preset.key().equals(key.trim())) {
                return preset;
            }
        }
        return null;
    }

    private static ParamPresets of(String key, String label, String note, ParamRanges ranges) {
        return of(key, label, note, ranges, BotMode.LOCAL);
    }

    private static ParamPresets of(String key, String label, String note, ParamRanges ranges, BotMode bot) {
        // 预设是代码里的常量，构造时先自校验，避免上线后才发现区间写反
        ranges.validate();
        return new ParamPresets(key, label, note, ranges, ranges.combos(), bot == null ? BotMode.LOCAL : bot);
    }
}
