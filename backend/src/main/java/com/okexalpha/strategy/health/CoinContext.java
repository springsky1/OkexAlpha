package com.okexalpha.strategy.health;

import com.okexalpha.domain.CoinProfile;

/**
 * 按币体检的输入快照。
 *
 * <p>做成一个扁平 record 而不是让规则各自去注入仓库，是为了让每条规则都是纯函数：
 * 同样的输入必然得到同样的结论。反事实回放、单元测试、事后复盘全部依赖这一点——
 * 如果规则内部自己去查库，任何一次历史重演都会因为数据变了而得出不同结论。</p>
 *
 * @param profile         该币画像；null 表示画像尚未算出
 * @param dataQuality     该币本轮的数据可信度（{@link DataQuality}）
 * @param expectedIntervalMs 该币自身 1 分钟 K 线的典型更新间隔（p99）
 * @param spreadNowBps    当前点差；null 表示盘口取不到
 * @param mmr             当前张数档位的维持保证金率
 */
public record CoinContext(String instId, boolean longSide, double markPx, double liqPx,
        boolean hasStop, double stopPx, double leverage, double notionalUsd, double marginUsd,
        double unrealizedPnlPct, long openedAtMs, double maxHoldHours, double mmr,
        CoinProfile profile, double er4h, double er30m, Double fundingRate, Long nextFundingTimeMs,
        long lastKlineTsMs, long expectedIntervalMs, Double spreadNowBps, String dataQuality, long nowMs) {

    public double heldHours() {
        return openedAtMs > 0L && nowMs > openedAtMs ? (nowMs - openedAtMs) / 3_600_000d : 0d;
    }

    public double sigma1hFrac() {
        return profile == null ? 0d : profile.sigma1hFrac();
    }

    public double distToLiqFrac() {
        return markPx > 0d && liqPx > 0d ? Math.abs(markPx - liqPx) / markPx : Double.NaN;
    }

    public double distToStopFrac() {
        return hasStop && markPx > 0d && stopPx > 0d ? Math.abs(markPx - stopPx) / markPx : Double.NaN;
    }
}

