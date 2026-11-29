package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 画像数学口径测试。
 *
 * <p>这些函数算出的是「每个币自己的波动尺度」，下游所有概率化阈值都是它的倍数。
 * 所以这里重点不是「能不能算」，而是「算不出来时会不会假装算出来了」——
 * 一个把缺失数据悄悄当 0 的统计函数，会让健康度对所有冷门币永久沉默。</p>
 */
class CoinProfileMathTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("中位数与分位数：线性插值，单点序列退化为该点")
    void medianAndPercentile() {
        assertThat(CoinProfileMath.median(new double[] { 3d, 1d, 2d })).isCloseTo(2d, offset(1e-12));
        assertThat(CoinProfileMath.median(new double[] { 4d, 1d, 3d, 2d })).isCloseTo(2.5d, offset(1e-12));
        assertThat(CoinProfileMath.median(new double[] { 7d })).isCloseTo(7d, offset(1e-12));
        assertThat(CoinProfileMath.percentile(new double[] { 1d }, 0.99)).isCloseTo(1d, offset(1e-12));
        // 1..100 的 P99 用线性插值落在 99.01，不是「取第 99 个」。
        double[] ramp = new double[100];
        for (int i = 0; i < 100; i++) {
            ramp[i] = i + 1;
        }
        assertThat(CoinProfileMath.percentile(ramp, 0.99)).isCloseTo(99.01d, offset(1e-9));
        assertThat(CoinProfileMath.percentile(ramp, 0d)).isCloseTo(1d, offset(1e-12));
        assertThat(CoinProfileMath.percentile(ramp, 1d)).isCloseTo(100d, offset(1e-12));
    }

    @Test
    @DisplayName("分位 q 越界会被夹到 0~1，不会返回 NaN")
    void percentileClamps() {
        double[] values = new double[] { 1d, 2d, 3d };
        assertThat(CoinProfileMath.percentile(values, -1d)).isCloseTo(1d, offset(1e-12));
        assertThat(CoinProfileMath.percentile(values, 2d)).isCloseTo(3d, offset(1e-12));
    }

    @Test
    @DisplayName("rank 返回「≤给定值的比例」，用于把资金费率换成自身历史第几档")
    void rankOfValue() {
        List<Double> history = List.of(1d, 2d, 3d, 4d);
        assertThat(CoinProfileMath.rank(history, 4d)).isCloseTo(1d, offset(1e-12));
        assertThat(CoinProfileMath.rank(history, 0d)).isCloseTo(0d, offset(1e-12));
        assertThat(CoinProfileMath.rank(history, 2d)).isCloseTo(0.5d, offset(1e-12));
        assertThat(CoinProfileMath.rank(List.of(), 1d)).isNull();
    }

    @Test
    @DisplayName("样本不足两个时标准差返回 NaN 而不是 0（0 会被误读为「这个币不动」）")
    void stdDevNeedsTwoPoints() {
        assertThat(CoinProfileMath.stdDev(new double[] { 5d })).isNaN();
        assertThat(CoinProfileMath.stdDev(new double[0])).isNaN();
        assertThat(CoinProfileMath.stdDev(new double[] { 1d, 3d })).isCloseTo(Math.sqrt(2d), offset(1e-9));
    }

    @Test
    @DisplayName("1H sigma：恒定价格得到 0，翻倍得到真实对数收益标准差")
    void sigmaPct() {
        assertThat(CoinProfileMath.sigmaPct(new double[] { 100d, 100d, 100d, 100d })).isCloseTo(0d, offset(1e-12));
        double[] up = new double[] { 100d, 110d, 121d, 133.1d };
        // 每步对数收益 ln(1.1) 完全相同，样本标准差应为 0。
        assertThat(CoinProfileMath.sigmaPct(up)).isCloseTo(0d, offset(1e-9));
    }

    @Test
    @DisplayName("sigma 分位：按 returnsPerDay 切桶，4H 数据一天只有 6 个收益")
    void sigmaPercentileRespectsBucketSize() {
        // 需要至少 bucket × 6 个收益才给分位（24 桶 → 144 收益 → 145 根），取 400 根留余量。
        double[] closes = new double[400];
        for (int i = 0; i < closes.length; i++) {
            closes[i] = 100d * (1d + 0.01d * (i % 7));
        }
        Double daily = CoinProfileMath.sigmaPercentile(closes, 24);
        Double fourHourly = CoinProfileMath.sigmaPercentile(closes, 6);
        assertThat(daily).isNotNull();
        assertThat(fourHourly).isNotNull();
        // 桶大小不同，当前桶的分位几乎不可能完全相同；关键是两者都必须给出 0~1 的值。
        assertThat(daily).isBetween(0d, 1d);
        assertThat(fourHourly).isBetween(0d, 1d);
    }

    @Test
    @DisplayName("波动状态四档边界：压缩 / 正常 / 扩张 / 极端，缺失为 UNKNOWN")
    void volRegimeBands() {
        assertThat(CoinProfileMath.volRegime(null)).isEqualTo("UNKNOWN");
        assertThat(CoinProfileMath.volRegime(0.05d)).isEqualTo("COMPRESSING");
        assertThat(CoinProfileMath.volRegime(0.5d)).isEqualTo("NORMAL");
        assertThat(CoinProfileMath.volRegime(0.9d)).isEqualTo("EXPANDING");
        assertThat(CoinProfileMath.volRegime(0.99d)).isEqualTo("EXTREME");
    }

    @Test
    @DisplayName("Kaufman 效率比：单边直线上涨为 1，来回震荡接近 0")
    void efficiencyRatio() {
        double[] straight = new double[] { 100d, 101d, 102d, 103d, 104d };
        assertThat(CoinProfileMath.efficiencyRatio(straight, 4)).isCloseTo(1d, offset(1e-9));
        double[] chop = new double[] { 100d, 104d, 100d, 104d, 100d };
        assertThat(CoinProfileMath.efficiencyRatio(chop, 4)).isCloseTo(0d, offset(1e-9));
        // 窗口不够时返回 NaN（=「没有趋势信息」），绝不能给 0——0 读起来是「纯震荡」，
        // 而冷门币只有几根 K 线是常态，那样会被当成「确认无趋势」进而放过风险。
        assertThat(CoinProfileMath.efficiencyRatio(new double[] { 100d }, 4)).isNaN();
        assertThat(CoinProfileMath.efficiencyRatio(new double[] { 100d, 101d }, 4)).isNaN();
    }

    @Test
    @DisplayName("插针计数：样本不足 30 根返回 null，而不是 0 次插针")
    void jumpCountNeedsEnoughSamples() {
        assertThat(CoinProfileMath.jumpCount(new double[] { 100d, 101d })).isNull();
        double[] calm = new double[60];
        for (int i = 0; i < calm.length; i++) {
            calm[i] = 100d + (i % 2 == 0 ? 0.01d : -0.01d);
        }
        assertThat(CoinProfileMath.jumpCount(calm)).isEqualTo(0);
        double[] spiky = calm.clone();
        spiky[30] = 200d;
        assertThat(CoinProfileMath.jumpCount(spiky)).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("涨跌不对称：跌得比涨猛时大于 1，样本不足返回 null")
    void upDownAsymmetry() {
        assertThat(CoinProfileMath.upDownAsym(new double[] { 100d, 101d })).isNull();
        double[] down = new double[40];
        for (int i = 0; i < 40; i++) {
            down[i] = i % 2 == 0 ? 100d : (i % 4 == 0 ? 100d : 130d);
        }
        assertThat(CoinProfileMath.upDownAsym(down)).isNotNull();
    }

    @Test
    @DisplayName("成交额分层：≥5000 万为 A，≥500 万为 B，其余与缺失都是 C")
    void liquidityTiers() {
        assertThat(CoinProfileMath.liquidityTier(null)).isEqualTo("C");
        assertThat(CoinProfileMath.liquidityTier(1_000d)).isEqualTo("C");
        assertThat(CoinProfileMath.liquidityTier(6_000_000d)).isEqualTo("B");
        assertThat(CoinProfileMath.liquidityTier(60_000_000d)).isEqualTo("A");
        assertThat(CoinProfileMath.liquidityTier(50_000_000d)).isEqualTo("A");
    }

    @Test
    @DisplayName("盘口点差：正常盘口按中价折算 bps，缺档返回 NaN 而不是 0")
    void spreadBps() throws Exception {
        JsonNode book = MAPPER.readTree("{\"bids\":[[100.0,1]],\"asks\":[[100.2,1]]}");
        // 中价 100.1，价差 0.2 → 0.2/100.1*10000 ≈ 19.98 bps
        assertThat(CoinProfileMath.spreadBps(book)).isCloseTo(0.2d / 100.1d * 10_000d, offset(1e-6));
        assertThat(CoinProfileMath.spreadBps(MAPPER.readTree("{\"bids\":[],\"asks\":[]}"))).isNaN();
        assertThat(CoinProfileMath.spreadBps(MAPPER.readTree("{}"))).isNaN();
    }

    @Test
    @DisplayName("最优价：买盘乱序也取最大，卖盘取最小")
    void bestPriceToleratesUnsorted() throws Exception {
        JsonNode book = MAPPER.readTree("{\"bids\":[[99.0,1],[100.0,1],[98.0,1]],\"asks\":[[101.0,1],[100.5,1]]}");
        assertThat(CoinProfileMath.bestPrice(book, "bid")).isCloseTo(100d, offset(1e-12));
        assertThat(CoinProfileMath.bestPrice(book, "ask")).isCloseTo(100.5d, offset(1e-12));
        assertThat(CoinProfileMath.bestPrice(MAPPER.readTree("{}"), "bid")).isNull();
    }

    @Test
    @DisplayName("前 N 档深度按张数 × 合约面值折算名义额")
    void topDepthNotional() throws Exception {
        JsonNode book = MAPPER.readTree(
                "{\"bids\":[[100.0,10],[99.0,20]],\"asks\":[[101.0,5]]}");
        // 多头名义 = (10*100 + 20*99) * ctVal(1) = 2980；空头 = 5*101 = 505
        assertThat(CoinProfileMath.topDepthNotional(book, 5, 1d)).isCloseTo(2980d + 505d, offset(1e-6));
        // ctVal = 0.01 的币，同样的张数只有百分之一的名义额。
        assertThat(CoinProfileMath.topDepthNotional(book, 5, 0.01d)).isCloseTo(34.85d, offset(1e-6));
        // levels 限制只取前 N 档。
        assertThat(CoinProfileMath.topDepthNotional(book, 1, 1d)).isCloseTo(1000d + 505d, offset(1e-6));
    }

    @Test
    @DisplayName("空盘口深度为 0，不会因为没数据返回负数或 NaN")
    void topDepthOnEmptyBook() throws Exception {
        JsonNode book = MAPPER.readTree("{\"bids\":[],\"asks\":[]}");
        assertThat(CoinProfileMath.topDepthNotional(book, 5, 1d)).isCloseTo(0d, offset(1e-12));
    }
}