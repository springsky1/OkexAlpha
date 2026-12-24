package com.okexalpha.service.strategy.running;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.domain.RunningEquityRecord;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.RunningEquityRepository;
import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;
import com.okexalpha.strategy.health.HealthRules;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 运行中订单聚合的口径测试。
 *
 * <p>这里守的是四件最容易被写坏的事：① 交易所持仓口径（本金=margin、交易所没给已实现时整列 null 而不是 0，
 * 给了就按「已实现 + 浮动」出合计）；
 * ② 官方马丁接口挂了本地账本不能跟着清空；③ 三类里任意一类炸掉其它类照常返回；
 * ④ kind 过滤与非法 kind 的语义分层（列表允许 all，曲线不允许）。</p>
 */
class RunningOrderServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AccountService accountService;
    private DcaBotRepository dcaBotRepository;
    private MartingaleBotService martingaleBotService;
    private RunningEquityRepository runningEquityRepository;
    private HealthStateRepository healthStateRepository;
    private RunningOrderService service;

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        dcaBotRepository = mock(DcaBotRepository.class);
        martingaleBotService = mock(MartingaleBotService.class);
        runningEquityRepository = mock(RunningEquityRepository.class);
        healthStateRepository = mock(HealthStateRepository.class);
        service = new RunningOrderService(accountService, dcaBotRepository, martingaleBotService,
                runningEquityRepository, healthStateRepository);
        // 默认「已平仓历史为空」：永续行的已实现整列留 null。要验归集的用例自己覆盖这条 stub。
        given(accountService.positionsHistory("SWAP", 100)).willReturn(closedEnvelope());
    }

    // ------------------------------------------------------------ PERP

    @Test
    @DisplayName("PERP：本金取 margin、交易所没给已实现时整列留 null、权益=本金+合计盈亏")
    void perpUsesMarginAndUpl() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("mgnMode", "cross");
        row.put("margin", "100");
        row.put("upl", "12.5");
        row.put("lever", "5");
        row.put("liqPx", "1000");
        row.put("avgPx", "40000");
        row.put("markPx", "40500");
        row.put("pos", "1");
        row.put("notionalUsd", "40500");
        row.put("uplRatio", "0.125");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));

        Map<String, Object> out = service.running("perp", null);
        Map<String, Object> item = first(out);

        assertThat(item).containsEntry("kind", "perp")
                .containsEntry("key", "BTC-USDT-SWAP|long")
                .containsEntry("title", "BTC-USDT-SWAP")
                .containsEntry("subtitle", "long cross")
                .containsEntry("state", "OPEN")
                .containsEntry("investedUsd", 100d)
                .containsEntry("unrealizedPnlUsd", 12.5d)
                .containsEntry("totalPnlUsd", 12.5d)
                .containsEntry("equityUsd", 112.5d);
        // 交易所没给「已实现」、已平仓历史也为空时必须是 null：写 0 会让「已实现 + 浮动 = 合计」看起来成立
        assertThat(item.get("realizedPnlUsd")).isNull();
        assertThat((double) item.get("returnPct")).isEqualTo(12.5d);
        assertThat(map(item.get("extra"))).containsEntry("lever", "5").containsEntry("openAvgPx", "40000");
        assertThat(out).containsEntry("total", 1);
        assertThat((List<?>) out.get("issues")).isEmpty();
    }

    @Test
    @DisplayName("PERP：交易所直接给了已实现时，合计=已实现+浮动，收益率按合计算")
    void perpUsesExchangeRealizedWhenPresent() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "ETH-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "200");
        row.put("upl", "-5");
        row.put("realizedPnl", "30");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));

        Map<String, Object> item = first(service.running("perp", null));

        assertThat(item).containsEntry("investedUsd", 200d)
                .containsEntry("realizedPnlUsd", 30d)
                .containsEntry("unrealizedPnlUsd", -5d)
                .containsEntry("totalPnlUsd", 25d)
                .containsEntry("equityUsd", 225d);
        assertThat((double) item.get("returnPct")).isEqualTo(12.5d);
    }

    @Test
    @DisplayName("PERP：交易所没给已实现时，从已平仓历史按 instId 归集，且只算本仓开仓之后的")
    void perpAggregatesRealizedFromClosedHistory() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "100");
        row.put("upl", "10");
        row.put("cTime", String.valueOf((long) OPEN_MS));
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        given(accountService.positionsHistory("SWAP", 100)).willReturn(closedEnvelope(
                // 本仓平掉的两段：合计 12
                closed("BTC-USDT-SWAP", "5", OPEN_MS + 1_000d),
                closed("BTC-USDT-SWAP", "7", OPEN_MS + 2_000d),
                // 同合约的旧仓，平仓时间早于本仓开仓 → 不能算进来
                closed("BTC-USDT-SWAP", "-100", OPEN_MS - 1_000d),
                // 别的合约
                closed("ETH-USDT-SWAP", "99", OPEN_MS + 1_000d)));

        Map<String, Object> item = first(service.running("perp", null));

        assertThat(item).containsEntry("realizedPnlUsd", 12d)
                .containsEntry("unrealizedPnlUsd", 10d)
                .containsEntry("totalPnlUsd", 22d)
                .containsEntry("equityUsd", 122d);
        assertThat((double) item.get("returnPct")).isEqualTo(22d);
    }

    @Test
    @DisplayName("PERP：已平仓历史取不到时只让已实现留 null，浮动盈亏照常出")
    void perpSurvivesClosedHistoryFailure() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "SOL-USDT-SWAP");
        row.put("posSide", "short");
        row.put("margin", "50");
        row.put("upl", "3");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        given(accountService.positionsHistory("SWAP", 100))
                .willThrow(new IllegalStateException("okx 50011 rate limited"));

        Map<String, Object> item = first(service.running("perp", null));

        assertThat(item.get("realizedPnlUsd")).isNull();
        assertThat(item).containsEntry("unrealizedPnlUsd", 3d)
                .containsEntry("totalPnlUsd", 3d)
                .containsEntry("equityUsd", 53d);
    }

    @Test
    @DisplayName("PERP：未配置凭证时该类返回空并给出一条 issue，不抛异常")
    void perpWithoutCredentialsDegradesToIssue() {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("configured", false);
        envelope.put("items", List.of());
        envelope.put("notice", "未配置完整凭证（环境变量 OKX_API_KEY …）");
        given(accountService.positions("SWAP")).willReturn(envelope);

        Map<String, Object> out = service.running("perp", null);

        assertThat((List<?>) out.get("items")).isEmpty();
        assertThat(map(firstIssue(out))).containsEntry("kind", "perp");
        assertThat((String) map(firstIssue(out)).get("message")).contains("未配置完整凭证");
    }

    // ------------------------------------------------------------ MARTINGALE

    @Test
    @DisplayName("MARTINGALE：官方接口失败时本地账本照常返回，pnl 为 null 且进 issues")
    void martingaleFallsBackToLocalLedger() {
        given(dcaBotRepository.liveBots()).willReturn(List.of(bot("4124", "BTC-USDT-SWAP", "long",
                DcaBotRow.STATE_RUNNING, 50d)));
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA))
                .willThrow(new IllegalStateException("okx 50011 rate limited"));

        Map<String, Object> out = service.running("martingale", null);
        Map<String, Object> item = first(out);

        assertThat(item).containsEntry("kind", "martingale")
                .containsEntry("key", "4124")
                .containsEntry("state", "running")
                .containsEntry("investedUsd", 50d);
        assertThat(item.get("totalPnlUsd")).isNull();
        assertThat(item.get("equityUsd")).isNull();
        assertThat(item.get("returnPct")).isNull();
        assertThat((String) map(firstIssue(out)).get("message")).contains("50011");
    }

    @Test
    @DisplayName("MARTINGALE：官方有、本地没有的 algoId 也要出现在列表里")
    void martingaleIncludesOfficialOnlyBots() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9001","instId":"ETH-USDT-SWAP","direction":"short",
                         "state":"running","investmentAmt":"80","totalPnl":"-6"}
                        """)));

        Map<String, Object> item = first(service.running("martingale", null));

        assertThat(item).containsEntry("key", "9001")
                .containsEntry("subtitle", "ETH-USDT-SWAP short")
                .containsEntry("investedUsd", 80d)
                .containsEntry("totalPnlUsd", -6d)
                .containsEntry("equityUsd", 74d);
        assertThat((double) item.get("returnPct")).isEqualTo(-7.5d);
    }

    @Test
    @DisplayName("MARTINGALE：持仓明细补齐数量/均价/名义/浮亏/杠杆，标记价缺失时退回持仓自带价")
    void martingaleListEnrichesPositions() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9002","instId":"BTC-USDT-SWAP","direction":"long","lever":"5",
                         "state":"running","investmentAmt":"100","totalPnl":"12"}
                        """)));
        given(martingaleBotService.positions("9002")).willReturn(List.of(json("""
                {"instId":"BTC-USDT-SWAP","sz":"2","avgPx":"40000","notionalUsd":"80000",
                 "upl":"-4.5","liqPx":"30000","markPx":"39900","lever":"5"}
                """)));

        Map<String, Object> item = first(service.running("martingale", null));

        assertThat(item).containsEntry("investedUsd", 100d)
                .containsEntry("totalPnlUsd", 12d)
                .containsEntry("equityUsd", 112d)
                .containsEntry("unrealizedPnlUsd", -4.5d)
                .containsEntry("side", "long");
        assertThat(map(item.get("extra"))).containsEntry("sz", 2d)
                .containsEntry("openAvgPx", 40000d)
                .containsEntry("notionalUsd", 80000d)
                .containsEntry("markPx", 39900d)
                .containsEntry("lever", 5d)
                .containsEntry("liqPx", 30000d)
                .containsEntry("positionKnown", true)
                .containsEntry("botPositionStatus", "OPEN");
        assertThat(item.get("realizedPnlUsd")).isNull();
        assertThat((double) item.get("returnPct")).isEqualTo(12d);
    }

    @Test
    @DisplayName("MARTINGALE：官方明确返回空持仓时显示 0 张、0 名义、无持仓，浮亏为 0 而非 null")
    void martingaleEmptyPositionIsExplicitZero() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9004","instId":"ETH-USDT-SWAP","direction":"short",
                         "state":"running","investmentAmt":"50","totalPnl":"0"}
                        """)));
        given(martingaleBotService.positions("9004")).willReturn(List.of());

        Map<String, Object> item = first(service.running("martingale", null));

        assertThat(item).containsEntry("unrealizedPnlUsd", 0d)
                .containsEntry("side", "short");
        assertThat(map(item.get("extra"))).containsEntry("sz", 0d)
                .containsEntry("notionalUsd", 0d)
                .containsEntry("positionKnown", true)
                .containsEntry("botPositionStatus", "EMPTY")
                .containsEntry("positionNote", "无持仓");
    }

    @Test
    @DisplayName("MARTINGALE：持仓明细调用失败时列留 null 并记 issue，不把失败读成空仓")
    void martingalePositionFailureKeepsUnknown() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9005","instId":"SOL-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"20","totalPnl":"1"}
                        """)));
        given(martingaleBotService.positions("9005")).willThrow(new IllegalStateException("okx 50011 rate limited"));

        Map<String, Object> out = service.running("martingale", null);
        Map<String, Object> item = first(out);

        assertThat(item.get("unrealizedPnlUsd")).isNull();
        assertThat(map(item.get("extra")))
                .containsEntry("positionKnown", false)
                .containsEntry("botPositionStatus", "UNAVAILABLE");
        assertThat(map(item.get("extra")).containsKey("sz")).isFalse();
        assertThat((String) map(firstIssue(out)).get("message")).contains("9005");
    }

    @Test
    @DisplayName("MARTINGALE：本地账本的空方向不能覆盖官方 direction")
    void martingalePrefersOfficialDirection() {
        given(dcaBotRepository.liveBots()).willReturn(List.of(bot("9006", "ADA-USDT-SWAP", "",
                DcaBotRow.STATE_RUNNING, 10d)));
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9006","instId":"ADA-USDT-SWAP","direction":"short","lever":"3",
                         "state":"running","investmentAmt":"10"}
                        """)));
        given(martingaleBotService.positions("9006")).willReturn(List.of());

        Map<String, Object> item = first(service.running("martingale", null));

        assertThat(item).containsEntry("side", "short")
                .containsEntry("subtitle", "ADA-USDT-SWAP short");
    }

    @Test
    @DisplayName("MARTINGALE：官方没给 totalPnl 时用 pnlRatio × investmentAmt 兜底")
    void martingaleFallsBackToPnlRatio() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9003","instId":"BTC-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"100","pnlRatio":"0.05"}
                        """)));
        given(martingaleBotService.positions("9003")).willReturn(List.of(json("""
                {"instId":"BTC-USDT-SWAP","sz":"1","avgPx":"100","notionalUsd":"100","upl":"2"}
                """)));

        Map<String, Object> item = first(service.running("martingale", null));

        assertThat(item).containsEntry("totalPnlUsd", 5d).containsEntry("equityUsd", 105d)
                .containsEntry("unrealizedPnlUsd", 2d);
        // 持仓明细目前不返回已实现：整列留 null，界面显示未知
        assertThat(item.get("realizedPnlUsd")).isNull();
    }

    // ------------------------------------------------------------ 健康度

    @Test
    @DisplayName("健康度：永续行带上该币的最差级别、命中规则与风险标签")
    void perpRowCarriesHealthOfCoin() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "100");
        row.put("upl", "5");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        given(healthStateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(
                        state(HealthObjectKind.COIN, "BTC-USDT-SWAP", HealthRules.POS_LIQ_PROXIMITY,
                                HealthLevel.WATCH, HealthLevel.OK),
                        state(HealthObjectKind.COIN, "BTC-USDT-SWAP", HealthRules.POS_STOP_PROXIMITY,
                                HealthLevel.WARN, HealthLevel.WATCH)));

        Map<String, Object> item = first(service.running("perp", null));
        Map<String, Object> health = map(item.get("health"));

        assertThat(health).containsEntry("objectKind", HealthObjectKind.COIN)
                .containsEntry("objectId", "BTC-USDT-SWAP")
                .containsEntry("covered", true)
                .containsEntry("level", HealthLevel.WARN)
                .containsEntry("prevLevel", HealthLevel.WATCH)
                .containsEntry("ruleCount", 2)
                .containsEntry("actionable", true)
                .containsEntry("worstRule", HealthRules.POS_STOP_PROXIMITY);
        // 标签只收行动级规则的维度，且去重：WATCH 那条同样是 MARGIN，合并成一条
        assertThat(tags(health)).containsExactly("MARGIN");
        // 逐条规则按严重度降序，WARN 在 WATCH 之前
        List<Map<String, Object>> rules = list(health.get("rules"));
        assertThat(rules).hasSize(2);
        assertThat(rules.get(0)).containsEntry("rule", HealthRules.POS_STOP_PROXIMITY)
                .containsEntry("level", HealthLevel.WARN);
        assertThat(rules.get(1)).containsEntry("rule", HealthRules.POS_LIQ_PROXIMITY);
    }

    @Test
    @DisplayName("健康度：马丁行按 algoId 取 BOT 对象的级别")
    void martingaleRowCarriesHealthOfBot() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9002","instId":"ETH-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"100","totalPnl":"7"}
                        """)));
        given(healthStateRepository.forObject(HealthObjectKind.BOT, "9002"))
                .willReturn(List.of(state(HealthObjectKind.BOT, "9002", HealthRules.DCA_UNPROTECTED,
                        HealthLevel.CRITICAL, HealthLevel.WARN)));

        Map<String, Object> health = map(first(service.running("martingale", null)).get("health"));

        assertThat(health).containsEntry("objectKind", HealthObjectKind.BOT)
                .containsEntry("objectId", "9002")
                .containsEntry("covered", true)
                .containsEntry("level", HealthLevel.CRITICAL)
                .containsEntry("worstRule", HealthRules.DCA_UNPROTECTED);
        Map<String, Object> rule = list(health.get("rules")).get(0);
        assertThat(rule).containsEntry("blocking", HealthRules.find(HealthRules.DCA_UNPROTECTED).blocking());
    }

    @Test
    @DisplayName("健康度：没有记录必须是「未覆盖」（null），不能假装 OK")
    void missingHealthStateIsNotOk() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "DOGE-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "10");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        given(healthStateRepository.forObject(HealthObjectKind.COIN, "DOGE-USDT-SWAP"))
                .willReturn(List.of());

        Map<String, Object> health = map(first(service.running("perp", null)).get("health"));

        assertThat(health).containsEntry("covered", false)
                .containsEntry("actionable", false)
                .containsEntry("ruleCount", 0);
        // 关键：level 与 worstRule 都是 null，前端据此画灰色「未覆盖」而不是绿色 OK
        assertThat(health.get("level")).isNull();
        assertThat(health.get("worstRule")).isNull();
        assertThat((List<?>) health.get("tags")).isEmpty();
        assertThat((List<?>) health.get("rules")).isEmpty();
    }

    @Test
    @DisplayName("健康度：状态表读失败不拖垮整个列表，按未覆盖降级")
    void healthFailureDegradesToUncovered() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "100");
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        given(healthStateRepository.forObject(anyString(), anyString()))
                .willThrow(new RuntimeException("db down"));

        Map<String, Object> out = service.running("perp", null);
        Map<String, Object> item = first(out);

        // 行还在、收益还在，只有健康度变成未知：附加信息不该让整页 500
        assertThat(item).containsEntry("investedUsd", 100d);
        assertThat((List<?>) out.get("issues")).isEmpty();
        assertThat(map(item.get("health"))).containsEntry("covered", false);
        assertThat(map(item.get("health")).get("level")).isNull();
    }

    // ------------------------------------------------------------ SHADOW 排除

    @Test
    @DisplayName("SHADOW：不再进运行中列表（既不出行也不碰策略中心）")
    void shadowExcludedFromRunningList() {
        Map<String, Object> out = service.running("shadow", null);

        assertThat((List<?>) out.get("items")).isEmpty();
        assertThat((List<?>) out.get("issues")).isEmpty();
        verifyNoInteractions(accountService);
    }

    // ------------------------------------------------------------ 容错 / 过滤

    @Test
    @DisplayName("某类抛异常时其它类照常返回（异常不外溢）")
    void oneKindFailingKeepsOthers() {
        given(accountService.positions("SWAP")).willThrow(new RuntimeException("boom"));
        given(dcaBotRepository.liveBots()).willReturn(List.of(bot("1", "BTC-USDT-SWAP", "long",
                DcaBotRow.STATE_RUNNING, 10d)));
        given(martingaleBotService.ongoing(anyString())).willReturn(List.of());

        Map<String, Object> out = service.running("all", null);
        List<Map<String, Object>> items = list(out.get("items"));

        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("kind", "martingale");
        assertThat((String) map(firstIssue(out)).get("message")).contains("boom");
    }

    @Test
    @DisplayName("kind 过滤：只跑对应那一类，其它类数据源一次都不碰")
    void kindFilterSkipsOtherSources() {
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(anyString())).willReturn(List.of());

        Map<String, Object> out = service.running("martingale", null);

        assertThat(out).containsEntry("kind", "martingale");
        verifyNoInteractions(accountService);
    }

    @Test
    @DisplayName("kind 非法：列表抛 all|perp|martingale|shadow，曲线抛不含 all 的提示")
    void invalidKindRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.running("bogus", null))
                .withMessage("kind must be one of all|perp|martingale|shadow");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.equity("bogus", "k", null))
                .withMessage("kind must be one of perp|martingale|shadow");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.equity("all", "k", null))
                .withMessage("kind must be one of perp|martingale|shadow");
    }

    @Test
    @DisplayName("曲线：key 缺失/空白直接 400，不查库")
    void equityRequiresKey() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.equity("perp", null, null))
                .withMessage("key is required");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.equity("perp", "  ", null))
                .withMessage("key is required");
        verifyNoInteractions(runningEquityRepository);
    }

    @Test
    @DisplayName("曲线：点字段齐全，按仓库返回的升序原样透出")
    void equityPointsCarryAllFields() {
        given(runningEquityRepository.series("PERP", "BTC-USDT-SWAP|long", 500)).willReturn(List.of(
                new RunningEquityRecord("PERP", "BTC-USDT-SWAP|long", 1_700_000_000_000L,
                        112.5d, 100d, null, 12.5d, 12.5d, 12.5d)));

        Map<String, Object> out = service.equity("perp", "BTC-USDT-SWAP|long", null);
        Map<String, Object> point = list(out.get("points")).get(0);

        assertThat(out).containsEntry("kind", "perp").containsEntry("key", "BTC-USDT-SWAP|long")
                .containsEntry("total", 1);
        assertThat(point).containsEntry("tsMs", 1_700_000_000_000L)
                .containsEntry("equityUsd", 112.5d)
                .containsEntry("investedUsd", 100d)
                .containsEntry("totalPnlUsd", 12.5d);
        assertThat(point).containsKeys("realizedPnlUsd", "unrealizedPnlUsd", "returnPct");
        assertThat(point.get("realizedPnlUsd")).isNull();
    }

    // ------------------------------------------------------------ 采样映射

    @Test
    @DisplayName("采样映射：卡片翻成采样行，kind 大写、key 原样、金额透传")
    void toEquityRecordsMapsCards() {
        Map<String, Object> perp = new LinkedHashMap<>();
        perp.put("kind", "perp");
        perp.put("key", "BTC-USDT-SWAP|long");
        perp.put("investedUsd", 100d);
        perp.put("equityUsd", 112.5d);
        perp.put("realizedPnlUsd", null);
        perp.put("unrealizedPnlUsd", 12.5d);
        perp.put("totalPnlUsd", 12.5d);
        perp.put("returnPct", 12.5d);

        List<RunningEquityRecord> rows = service.toEquityRecords(List.of(perp), 1_700_000_000_000L);

        assertThat(rows).hasSize(1);
        RunningEquityRecord row = rows.get(0);
        assertThat(row.itemKind()).isEqualTo(RunningEquityRecord.KIND_PERP);
        assertThat(row.itemKey()).isEqualTo("BTC-USDT-SWAP|long");
        assertThat(row.tsMs()).isEqualTo(1_700_000_000_000L);
        assertThat(row.equityUsd()).isEqualTo(112.5d);
        assertThat(row.realizedPnlUsd()).isNull();
    }

    // ------------------------------------------------------------ 纯函数

    @Test
    @DisplayName("sumPnl：一边为 null 时返回另一边，两边都 null 才 null；已实现 0 是有效值")
    void sumPnlKeepsNullSemantics() {
        assertThat(RunningOrderService.sumPnl(10d, 5d)).isEqualTo(15d);
        assertThat(RunningOrderService.sumPnl(null, 5d)).isEqualTo(5d);
        assertThat(RunningOrderService.sumPnl(10d, null)).isEqualTo(10d);
        assertThat(RunningOrderService.sumPnl(null, null)).isNull();
        // 交易所明确说「已实现 = 0」时不能退化成「不知道」
        assertThat(RunningOrderService.sumPnl(0d, 5d)).isEqualTo(5d);
    }

    @Test
    @DisplayName("realizedOf：只归集同 instId 且平仓时间不早于开仓的行")
    void realizedOfFiltersByInstAndOpenTime() {
        List<Map<String, Object>> closed = List.of(
                closed("BTC-USDT-SWAP", "5", OPEN_MS + 1_000d),
                closed("BTC-USDT-SWAP", "-2", OPEN_MS + 5_000d),
                closed("BTC-USDT-SWAP", "100", OPEN_MS - 1d),
                closed("ETH-USDT-SWAP", "9", OPEN_MS + 1_000d));

        assertThat(RunningOrderService.realizedOf(closed, "BTC-USDT-SWAP", OPEN_MS)).isEqualTo(3d);
        // 开仓时间未知时不做截断（宁可多算也不要把整列打成 0）
        assertThat(RunningOrderService.realizedOf(closed, "BTC-USDT-SWAP", null)).isEqualTo(103d);
        assertThat(RunningOrderService.realizedOf(closed, "DOGE-USDT-SWAP", OPEN_MS)).isNull();
        assertThat(RunningOrderService.realizedOf(List.of(), "BTC-USDT-SWAP", OPEN_MS)).isNull();
    }

    @Test
    @DisplayName("equity/returnPct：本金为 0 或 null 时不算收益率，任一 null 权益即为 null")
    void equityAndReturnPctMath() {
        assertThat(RunningOrderService.equity(100d, 20d)).isEqualTo(120d);
        assertThat(RunningOrderService.equity(null, 20d)).isNull();
        assertThat(RunningOrderService.equity(100d, null)).isNull();
        assertThat(RunningOrderService.returnPct(100d, 20d)).isEqualTo(20d);
        assertThat(RunningOrderService.returnPct(0d, 20d)).isNull();
        assertThat(RunningOrderService.returnPct(null, 20d)).isNull();
        assertThat(RunningOrderService.returnPct(100d, null)).isNull();
    }

    @Test
    @DisplayName("num：OKX 的字符串金额 / 空串 / 非数字都能安全转 double")
    void numParsesOkxStrings() {
        assertThat(RunningOrderService.num("12.5")).isEqualTo(12.5d);
        assertThat(RunningOrderService.num(12.5d)).isEqualTo(12.5d);
        assertThat(RunningOrderService.num("")).isNull();
        assertThat(RunningOrderService.num(null)).isNull();
        assertThat(RunningOrderService.num("abc")).isNull();
        assertThat(RunningOrderService.num("NaN")).isNull();
    }

    @Test
    @DisplayName("epochMs：数字、数字字符串、ISO 时间都能解析；非法输入返回 null")
    void epochMsParsesOpenTime() {
        long ms = 1_760_000_000_123L;
        assertThat(RunningOrderService.epochMs(String.valueOf(ms))).isEqualTo(ms);
        assertThat(RunningOrderService.epochMs(ms)).isEqualTo(ms);
        assertThat(RunningOrderService.epochMs("2026-11-01T00:00:00Z"))
                .isEqualTo(OffsetDateTime.parse("2026-11-01T00:00:00Z").toInstant().toEpochMilli());
        assertThat(RunningOrderService.epochMs(" ")).isNull();
        assertThat(RunningOrderService.epochMs("abc")).isNull();
        assertThat(RunningOrderService.epochMs(null)).isNull();
    }

    @Test
    @DisplayName("开仓时间：永续取持仓 cTime，马丁优先官方 cTime，缺失时退回本地创建时间")
    void openedAtMsExposedForPerpAndMartingale() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "100");
        row.put("upl", "5");
        row.put("cTime", String.valueOf((long) OPEN_MS));
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));
        Map<String, Object> perp = first(service.running("perp", null));
        assertThat(perp.get("openedAtMs")).isEqualTo((long) OPEN_MS);
        assertThat(map(perp.get("extra"))).containsEntry("openedAtMs", (long) OPEN_MS);

        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9101","instId":"ETH-USDT-SWAP","direction":"short",
                         "state":"running","investmentAmt":"80","totalPnl":"-6","cTime":"1760000000123"}
                        """)));
        Map<String, Object> official = first(service.running("martingale", null));
        assertThat(official.get("openedAtMs")).isEqualTo(1_760_000_000_123L);

        given(dcaBotRepository.liveBots()).willReturn(List.of(bot("9102", "SOL-USDT-SWAP", "long",
                DcaBotRow.STATE_RUNNING, 50d)));
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of());
        Map<String, Object> local = first(service.running("martingale", null));
        assertThat(local.get("openedAtMs")).isEqualTo(1_760_000_000_000L);
    }

    @Test
    @DisplayName("停滞口径-永续：优先最近成交，缺失回退持仓 uTime，无记录为 null")
    void perpActivityUsesLatestFillThenPositionUpdate() {
        long opened = (long) OPEN_MS;
        long fillOld = opened + 60_000L;
        long fillNew = opened + 120_000L;
        long updated = opened + 300_000L;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", "BTC-USDT-SWAP");
        row.put("posSide", "long");
        row.put("margin", "100");
        row.put("upl", "5");
        row.put("cTime", String.valueOf(opened));
        row.put("uTime", String.valueOf(updated));
        given(accountService.positions("SWAP")).willReturn(positionsEnvelope(row));

        Map<String, Object> fillOldRow = new LinkedHashMap<>();
        fillOldRow.put("instId", "BTC-USDT-SWAP");
        fillOldRow.put("posSide", "long");
        fillOldRow.put("fillTime", String.valueOf(fillOld));
        fillOldRow.put("side", "buy");
        Map<String, Object> fillNewRow = new LinkedHashMap<>();
        fillNewRow.put("instId", "BTC-USDT-SWAP");
        fillNewRow.put("posSide", "long");
        fillNewRow.put("fillTime", String.valueOf(fillNew));
        fillNewRow.put("side", "sell");
        Map<String, Object> fills = new LinkedHashMap<>();
        fills.put("ok", true);
        fills.put("items", List.of(fillOldRow, fillNewRow));
        given(accountService.fills("SWAP", 100)).willReturn(fills);

        Map<String, Object> item = first(service.running("perp", null));
        assertThat(item).containsEntry("lastActivityAtMs", fillNew)
                .containsEntry("lastActivityType", "卖出成交")
                .containsEntry("lastActivitySource", "fill");
        assertThat(map(item.get("extra"))).containsEntry("lastActivityAtMs", fillNew)
                .containsEntry("lastActivityType", "卖出成交")
                .containsEntry("lastActivitySource", "fill");

        fills.put("items", List.of());
        Map<String, Object> fallback = first(service.running("perp", null));
        assertThat(fallback).containsEntry("lastActivityAtMs", updated)
                .containsEntry("lastActivityType", "持仓变动")
                .containsEntry("lastActivitySource", "positionUpdate");

        row.remove("uTime");
        Map<String, Object> none = first(service.running("perp", null));
        assertThat(none.get("lastActivityAtMs")).isNull();
        assertThat(none.get("lastActivitySource")).isNull();
    }

    @Test
    @DisplayName("停滞口径-马丁：取最新已成交子订单，失败或仅挂单时保持未知")
    void martingaleActivityUsesLatestSubOrderThenOngoingUpdate() {
        long opened = (long) OPEN_MS;
        long subOld = opened + 60_000L;
        long subNew = opened + 180_000L;
        long updated = opened + 600_000L;
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9201","instId":"ETH-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"80","totalPnl":"1","cTime":"%d","uTime":"%d"}
                        """.formatted(opened, updated))));
        given(martingaleBotService.currentCycleSubOrders("9201")).willReturn(List.of(
                json("{\"fillTime\":\"%d\",\"side\":\"buy\"}".formatted(subOld)),
                json("{\"fillTime\":\"%d\",\"side\":\"sell\"}".formatted(subNew))));

        Map<String, Object> item = first(service.running("martingale", null));
        assertThat(item).containsEntry("lastActivityAtMs", subNew)
                .containsEntry("lastActivityType", "止盈卖出")
                .containsEntry("lastActivitySource", "subOrder");
        assertThat(map(item.get("extra"))).containsEntry("lastActivityAtMs", subNew);

        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9202","instId":"SOL-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"50","totalPnl":"0","cTime":"%d","uTime":"%d"}
                        """.formatted(opened, updated))));
        given(martingaleBotService.currentCycleSubOrders("9202")).willThrow(new IllegalStateException("502"));
        Map<String, Object> fallback = first(service.running("martingale", null));
        assertThat(fallback.get("lastActivityAtMs")).isNull();
        assertThat(fallback.get("lastActivitySource")).isNull();

        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of());
        given(dcaBotRepository.liveBots()).willReturn(List.of(bot("9203", "SOL-USDT-SWAP", "long",
                DcaBotRow.STATE_RUNNING, 50d)));
        Map<String, Object> local = first(service.running("martingale", null));
        assertThat(local.get("lastActivityAtMs")).isNull();
        assertThat(local.get("lastActivitySource")).isNull();
    }

    @Test
    @DisplayName("停滞口径-马丁：等待成交的挂单不算成交活动，只认已成交子订单")
    void martingaleActivityIgnoresUnfilledSubOrders() {
        long opened = (long) OPEN_MS;
        long filledAt = opened + 120_000L;
        long pendingAt = opened + 300_000L;
        long updated = opened + 600_000L;
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9204","instId":"ACH-USDT-SWAP","direction":"short",
                         "state":"running","investmentAmt":"1","totalPnl":"0.05","cTime":"%d","uTime":"%d"}
                        """.formatted(opened, updated))));
        given(martingaleBotService.currentCycleSubOrders("9204")).willReturn(List.of(
                json("{\"cycleId\":\"3\",\"side\":\"buy\",\"ordType\":\"limit\",\"state\":\"live\",\"filledSz\":\"0\",\"fillTime\":\"\",\"cTime\":\"%d\",\"uTime\":\"%d\"}".formatted(pendingAt, updated)),
                json("{\"cycleId\":\"2\",\"side\":\"sell\",\"ordType\":\"limit\",\"state\":\"filled\",\"filledSz\":\"100\",\"fillTime\":\"%d\",\"cTime\":\"%d\",\"uTime\":\"%d\"}".formatted(filledAt, filledAt, filledAt))));

        Map<String, Object> item = first(service.running("martingale", null));
        assertThat(item).containsEntry("lastActivityAtMs", filledAt)
                .containsEntry("lastActivitySource", "subOrder");
    }

    @Test
    @DisplayName("停滞口径-马丁：子订单结果缓存，重复刷新不重复调用")
    void martingaleActivityCacheAvoidsRepeatedSubOrderCalls() {
        long opened = (long) OPEN_MS;
        long fill = opened + 90_000L;
        given(dcaBotRepository.liveBots()).willReturn(List.of());
        given(martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)).willReturn(List.of(
                json("""
                        {"algoId":"9301","instId":"ETH-USDT-SWAP","direction":"long",
                         "state":"running","investmentAmt":"80","totalPnl":"1","cTime":"%d"}
                        """.formatted(opened))));
        given(martingaleBotService.currentCycleSubOrders("9301")).willReturn(List.of(
                json("{\"fillTime\":\"%d\",\"side\":\"buy\"}".formatted(fill))));

        Map<String, Object> first = first(service.running("martingale", null));
        Map<String, Object> second = first(service.running("martingale", null));
        assertThat(first.get("lastActivityAtMs")).isEqualTo(fill);
        assertThat(second.get("lastActivityAtMs")).isEqualTo(fill);
        verify(martingaleBotService, org.mockito.Mockito.times(1)).currentCycleSubOrders("9301");
    }

    // ------------------------------------------------------------ 辅助

    private static Map<String, Object> positionsEnvelope(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", true);
        out.put("ok", true);
        out.put("items", List.of(row));
        return out;
    }

    private static Map<String, Object> closedEnvelope(Map<String, Object>... rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", true);
        out.put("ok", true);
        out.put("items", List.of(rows));
        return out;
    }

    /** 开仓时间 2026-11-01T00:00:00Z，用来区分「本仓平仓」与「同合约旧仓」。 */
    private static final double OPEN_MS =
            OffsetDateTime.parse("2026-11-01T00:00:00Z").toInstant().toEpochMilli();

    private static Map<String, Object> closed(String instId, String realizedPnl, double closeMs) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("instId", instId);
        row.put("posSide", "net");
        row.put("realizedPnl", realizedPnl);
        row.put("uTime", String.valueOf((long) closeMs));
        return row;
    }

    private static DcaBotRow bot(String algoId, String instId, String side, String state, Double investmentUsd) {
        return new DcaBotRow(algoId, instId, MartingaleBotService.ALGO_TYPE_CONTRACT_DCA, side, state,
                OffsetDateTime.parse("2026-11-01T00:00:00Z"), "{}", 1, investmentUsd, null, null,
                1_760_000_000_000L, OffsetDateTime.parse("2026-11-01T00:00:00Z"),
                OffsetDateTime.parse("2026-11-29T00:00:00Z"), null, null, DcaBotRow.SOURCE_CREATE);
    }

    @SuppressWarnings("unchecked")
    private static List<String> tags(Map<String, Object> health) {
        return (List<String>) health.get("tags");
    }

    private static HealthStateRow state(String objectKind, String objectId, String rule, String level,
            String prevLevel) {
        return new HealthStateRow(objectKind, objectId, rule, level, prevLevel, 1, 0,
                OffsetDateTime.parse("2026-11-30T10:00:00Z"), null, null, null, null,
                OffsetDateTime.parse("2026-11-30T10:00:00Z"));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static Map<String, Object> first(Map<String, Object> envelope) {
        return list(envelope.get("items")).get(0);
    }

    private static Object firstIssue(Map<String, Object> envelope) {
        return ((List<?>) envelope.get("issues")).get(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
