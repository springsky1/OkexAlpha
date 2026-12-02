package com.okexalpha.domain;

/**
 * 一轮筛选里单个币的去留明细（okx_screen_row 的一行）。
 *
 * <p>被过滤掉的币也要落行，否则事后无法回答「为什么没选它」。
 * 未通过硬过滤时 {@code score} 与 {@code rank} 必须为 null：
 * 不给没资格参与的币打分，免得它靠一个假分数挤进排序。</p>
 *
 * @param id             主键，未落库时可为 0
 * @param snapshotId     所属快照
 * @param instId         合约标识，如 BTC-USDT-SWAP
 * @param score          综合分（0~100），未通过为 null
 * @param rank           本轮通过者名次（1 起），未通过为 null
 * @param passed         是否通过硬过滤
 * @param rejectCode     命中的硬过滤原因码，通过为 null
 * @param componentsJson 各因子原始值与分位（jsonb 文本）
 */
public record ScreenRow(
        long id,
        long snapshotId,
        String instId,
        Double score,
        Integer rank,
        boolean passed,
        String rejectCode,
        String componentsJson) {
}