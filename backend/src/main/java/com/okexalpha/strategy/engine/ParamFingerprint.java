package com.okexalpha.strategy.engine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 策略参数指纹：把「一组会互相挤占影子名额的参数」折成一个稳定短字符串。
 *
 * <p>为什么需要：影子账本的名额是按策略算的，但同一个币可以被多个<b>参数完全相同</b>的策略同时持有——
 * 实测 300 笔 OPEN 影子仓是 50 个币 × 6 个策略的完全重叠，其中 4 个策略参数逐字相同。
 * 这种重叠让「策略之间比谁更好」彻底失效：样本不独立，同一段行情被记了 4 遍。
 * 指纹就是去重的键：同一 (币, 方向, 指纹) 在账本里已有 OPEN 持仓时不再重复开仓。</p>
 *
 * <p>指纹只取 {@link StrategyParams#key()}（方向/杠杆/层数/层距/层倍/止盈/止损），
 * 刻意不含资金与成本项：同一套交易逻辑换了权益额度仍然只有一份样本，
 * 而费率/滑点的差异只影响盈亏数字、不影响「这笔交易在哪里进出」。</p>
 */
public final class ParamFingerprint {

    /** 指纹长度（sha-256 十六进制前 16 位，碰撞概率远低于任何实际策略数量）。 */
    private static final int LENGTH = 16;

    private ParamFingerprint() {
    }

    /** 参数指纹；params 为 null 时返回 null（调用方按「没有指纹」处理，不做去重）。 */
    public static String of(StrategyParams params) {
        if (params == null) {
            return null;
        }
        return hash(params.key());
    }

    static String hash(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(LENGTH);
            for (int i = 0; i < LENGTH / 2 && i < digest.length; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 是 JDK 必备算法，理论上不可达；真出现时退回 key 本身，宁可少去重也不能丢记账
            return key.length() <= 64 ? key : key.substring(0, 64);
        }
    }
}