package com.okexalpha.web.dto;

/**
 * 切换交易模式（页面开关）。
 *
 * @param mode    目标模式：SHADOW / DEMO / REAL
 * @param actor   操作人（审计列 updated_by）
 * @param confirm 切到 REAL 时的确认口令 CONFIRM-REAL-TRADING
 */
public record TradingModeRequest(String mode, String actor, String confirm) {
}
