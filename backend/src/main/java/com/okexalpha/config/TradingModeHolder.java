package com.okexalpha.config;

import java.util.Locale;

/**
 * 运行期交易模式覆盖（页面手动切换）。
 *
 * <p>语义：「覆盖值优先，缺省回落 yml」。调用方一律写
 * {@code TradingModeHolder.effectiveOr(<yml 值>)}，因此没有覆盖时行为与改动前完全一致，
 * 也不存在「服务未初始化就读到 null」的启动顺序问题。</p>
 *
 * <p>写入方只有 {@code TradingModeService}（持久化到 okx_runtime_setting 后再更新本类），
 * 读取方为 {@code TradingGate}、{@code OkxTradeClient}、{@code AccountService}、
 * {@code HealthCheckEngine}、{@code LiveTradingService}。</p>
 */
public final class TradingModeHolder {

    public static final String SHADOW = "SHADOW";
    public static final String DEMO = "DEMO";
    public static final String REAL = "REAL";

    private static volatile String override;

    private TradingModeHolder() {
    }

    /** 覆盖值为空时返回调用方给的 yml 默认值。 */
    public static String effectiveOr(String configuredDefault) {
        String current = override;
        return current != null ? current : configuredDefault;
    }

    /** 当前覆盖值，null 表示「跟随 yml」。 */
    public static String override() {
        return override;
    }

    public static void setOverride(String mode) {
        override = mode == null || mode.isBlank() ? null : mode.trim().toUpperCase(Locale.ROOT);
    }

    public static void clear() {
        override = null;
    }
}
