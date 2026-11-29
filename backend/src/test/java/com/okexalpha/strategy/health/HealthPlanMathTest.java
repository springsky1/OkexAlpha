package com.okexalpha.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 参数快照 → 层位计划 的还原口径测试。
 *
 * <p>这里守的是「快照里的数字可能是字符串」这一条：MartingaleBotService 用 fmt() 写入快照，
 * 所以 pxSteps / slPct / initOrdAmt 全是字符串。只要有一处按 Number 强转，整台机器人的
 * 层位、止损、生存概率就全部算不出来，最后表现为「规则一片 OK」——比报错更危险。</p>
 */
class HealthPlanMathTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    @Test
    @DisplayName("字符串参数快照能还原出可用的层位计划")
    void parsesStringSnapshot() {
        JsonNode params = json("""
                {"direction":"long","leverage":"5","maxSafetyOrds":"7","pxSteps":"0.01",
                 "pxStepsMult":"1","volMult":"1.5","tpPct":"0.02","slPct":"0.1",
                 "initOrdAmt":"3","safetyOrdAmt":"4.5","ctVal":"0.01"}
                """);
        StressEngine.Plan plan = HealthPlanMath.planFromSnapshot("BTC-USDT-SWAP", params, 100d);
        assertThat(plan).isNotNull();
        assertThat(plan.usable()).isTrue();
        assertThat(plan.longSide()).isTrue();
        assertThat(plan.leverage()).isEqualTo(5d);
        assertThat(plan.maxSafetyOrds()).isEqualTo(7);
        assertThat(plan.pxSteps()).isEqualTo(0.01d);
        assertThat(plan.pxStepsMult()).isEqualTo(1d);
        assertThat(plan.volMult()).isEqualTo(1.5d);
        assertThat(plan.tpPct()).isEqualTo(0.02d);
        assertThat(plan.slPct()).isEqualTo(0.1d);
        assertThat(plan.initMarginUsd()).isEqualTo(3d);
        assertThat(plan.safetyMarginUsd()).isEqualTo(4.5d);
        assertThat(plan.ctVal()).isEqualTo(0.01d);
        assertThat(plan.anchorPx()).isEqualTo(100d);
        assertThat(plan.layerCount()).isEqualTo(8);
    }

    @Test
    @DisplayName("数值型参数同样可用，且缺省倍数按 1 处理")
    void parsesNumericSnapshotWithDefaults() {
        JsonNode params = json("""
                {"direction":"short","leverage":3,"maxSafetyOrds":2,"pxSteps":0.02,
                 "initOrdAmt":2,"safetyOrdAmt":2,"ctVal":1}
                """);
        StressEngine.Plan plan = HealthPlanMath.planFromSnapshot("ETH-USDT-SWAP", params, 2000d);
        assertThat(plan).isNotNull();
        assertThat(plan.longSide()).isFalse();
        assertThat(plan.pxStepsMult()).isEqualTo(1d);
        assertThat(plan.volMult()).isEqualTo(1d);
        assertThat(plan.slPct()).isZero();
        assertThat(plan.tpPct()).isZero();
    }

    @Test
    @DisplayName("没有加仓层时层距缺省不影响可用性")
    void zeroSafetyOrdersStaysUsable() {
        JsonNode params = json("""
                {"direction":"long","leverage":2,"maxSafetyOrds":0,"initOrdAmt":5,"ctVal":0.1}
                """);
        StressEngine.Plan plan = HealthPlanMath.planFromSnapshot("SOL-USDT-SWAP", params, 150d);
        assertThat(plan).isNotNull();
        assertThat(plan.usable()).isTrue();
        assertThat(plan.layerCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("缺杠杆或标记价非法时不出计划，由上层判 UNKNOWN")
    void rejectsIncompleteSnapshot() {
        assertThat(HealthPlanMath.planFromSnapshot("X-USDT-SWAP", json("{\"initOrdAmt\":3}"), 10d)).isNull();
        assertThat(HealthPlanMath.planFromSnapshot("X-USDT-SWAP",
                json("{\"leverage\":5,\"initOrdAmt\":3,\"ctVal\":1}"), 0d)).isNull();
        assertThat(HealthPlanMath.planFromSnapshot("X-USDT-SWAP", null, 10d)).isNull();
        assertThat(HealthPlanMath.planFromSnapshot("X-USDT-SWAP", json("{}"), 10d)).isNull();
    }

    @Test
    @DisplayName("官方 tpPriceRange 是价格，按锚点价折成止盈比例")
    void derivesTpPctFromTpPrice() {
        // O-USDT 实测：均价 0.82827、tpPriceRange 0.8307570388888888 → 约 0.3% 的止盈。
        JsonNode params = json("""
                {"direction":"long","leverage":"5","initOrdAmt":"3","ctVal":"10",
                 "tpPrice":"0.8307570388888888"}
                """);
        StressEngine.Plan plan = HealthPlanMath.planFromSnapshot("O-USDT-SWAP", params, 0.82827d);
        assertThat(plan).isNotNull();
        assertThat(plan.tpPct()).isCloseTo(0.003d, org.assertj.core.data.Offset.offset(0.0005d));
    }

    @Test
    @DisplayName("同时有 tpPct 与 tpPrice 时以本地建的 tpPct 为准")
    void prefersLocalTpPct() {
        JsonNode params = json("{\"leverage\":\"2\",\"initOrdAmt\":\"5\",\"ctVal\":\"1\","
                + "\"tpPct\":\"0.02\",\"tpPrice\":\"1.5\"}");
        assertThat(HealthPlanMath.tpPct(params, 1d)).isEqualTo(0.02d);
    }

    @Test
    @DisplayName("没有止盈字段时按 0 处理，规则层判不适用而不是猜")
    void noBothTpFieldsMeansZero() {
        JsonNode params = json("{\"leverage\":\"2\",\"initOrdAmt\":\"5\",\"ctVal\":\"1\"}");
        assertThat(HealthPlanMath.tpPct(params, 100d)).isZero();
        assertThat(HealthPlanMath.tpPct(json("{\"tpPrice\":\"1.2\"}"), 0d)).isZero();
    }
}