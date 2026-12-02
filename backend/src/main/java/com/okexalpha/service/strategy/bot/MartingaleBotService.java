package com.okexalpha.service.strategy.bot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.strategy.engine.ShadowSizing;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.LayerStepPolicy;

import tools.jackson.databind.JsonNode;

/**
 * 官方「合约马丁机器人」（{@code /api/v5/tradingBot/dca/*}，algoOrdType=contract_dca）的本地封装。
 *
 * <p>为什么用官方机器人而不是本地自建马丁：交易所负责加仓触发、止盈、止损与仓位生命周期，
 * 本地不再需要 5 秒轮询盯价，也不会出现「真实单只有开仓、从不加仓/止盈」的裸奔状态。</p>
 *
 * <p>参数映射（本地策略参数 → 官方字段）：</p>
 * <ul>
 *   <li>方向 → {@code direction}（long / short）</li>
 *   <li>杠杆 → {@code lever}</li>
 *   <li>最大加仓层数 → {@code maxSafetyOrds}</li>
 *   <li>加仓间距百分比 → {@code pxSteps}（0.01 = 1%）</li>
 *   <li>加仓间距倍数 → {@code pxStepsMult}</li>
 *   <li>加仓金额倍数 → {@code volMult}</li>
 *   <li>止盈百分比 → {@code tpPct}（本地已是价格百分比，直接映射）</li>
 *   <li>止损百分比 → {@code slPct}（本地是「亏掉保证金的百分比」，官方是「价格跌幅」，须除以杠杆折算）</li>
 * </ul>
 *
 * <p>金额口径与全系统一致：首单与加仓单都按平台最小下单量的美元名义除以杠杆换算成保证金金额，
 * 因此 {@code initOrdAmt = minSz × 每张名义 / lever}（合约马丁的金额字段是保证金，不是名义）。</p>
 */
@Service
public class MartingaleBotService {

    private static final Logger log = LoggerFactory.getLogger(MartingaleBotService.class);

    /** 官方合约马丁（DCA）的 algoOrdType。 */
    public static final String ALGO_TYPE_CONTRACT_DCA = "contract_dca";
    /**
     * 官方合约马丁首单金额下限（USDT）：实测 initOrdAmt=1 会被拒（sCode=1 且 sMsg 为空，极易误判成参数错），
     * initOrdAmt=2 起可用；因此低于 2U 一律抬到 2U，保证「按平台最低金额」不会因低于官方机器人门槛而失败。
     */
    public static final double MIN_INIT_ORD_AMT_USD = ShadowSizing.MIN_DCA_INIT_MARGIN_USD;
    /**
     * 首单金额升级档位。官方对部分合约要求的首单金额高于「最小下单名义 / 杠杆」：
     * 实测 ARX-USDT-SWAP 在 initOrdAmt=2 / 2.2 / 2.5 都被拒（sCode=1，sMsg 空串），2.6 才通过；
     * ARM-USDT-SWAP 在 2.5 被拒、3 通过。这类拒绝只回一个空错误信息，无法事先从最小下单量表推出来，
     * 因此被拒时按 2 / 4 / 8 倍逐步抬高金额重试，取第一次被官方接受的金额（最多 4 次尝试）。
     */
    private static final double[] INIT_ORD_AMT_ESCALATIONS = {1d, 2d, 4d, 8d};

    private final OkxTradeClient tradeClient;
    private final ShadowRepository shadowRepository;
    private final StrategyRepository strategyRepository;
    private final ShadowEngine shadowEngine;

    /**
     * 币种画像来源（可缺省）：取到 sigma 时按波动决定加仓层距，取不到就沿用配置值。
     *
     * <p>可为 null：单测里的 4 参构造不注入它，行为与旧版完全一致。</p>
     */
    private final CoinProfileService coinProfileService;

    public MartingaleBotService(OkxTradeClient tradeClient, ShadowRepository shadowRepository,
            StrategyRepository strategyRepository, ShadowEngine shadowEngine) {
        this(tradeClient, shadowRepository, strategyRepository, shadowEngine, null);
    }

    @Autowired
    public MartingaleBotService(OkxTradeClient tradeClient, ShadowRepository shadowRepository,
            StrategyRepository strategyRepository, ShadowEngine shadowEngine,
            CoinProfileService coinProfileService) {
        this.tradeClient = tradeClient;
        this.shadowRepository = shadowRepository;
        this.strategyRepository = strategyRepository;
        this.shadowEngine = shadowEngine;
        this.coinProfileService = coinProfileService;
    }

    // ------------------------------------------------------------------ 只读

    /**
     * 进行中的马丁机器人。
     *
     * <p>官方 {@code /dca/ongoing-list} 的 algoOrdType 是必填项（不传直接 50014
     * "Parameter algoOrdType can not be empty."），所以这里默认只查合约马丁。</p>
     */
    public List<JsonNode> ongoing(String algoOrdType) {
        String type = blankToNull(algoOrdType);
        return tradeClient.dcaOngoing(type == null ? ALGO_TYPE_CONTRACT_DCA : type);
    }

    /** 历史马丁机器人。 */
    public List<JsonNode> history(String algoOrdType, String algoId, Integer limit) {
        return tradeClient.dcaHistory(algoOrdType == null || algoOrdType.isBlank() ? ALGO_TYPE_CONTRACT_DCA : algoOrdType,
                blankToNull(algoId), limit);
    }

    /** 某机器人当前的持仓与浮盈。 */
    public List<JsonNode> positions(String algoId) {
        if (algoId == null || algoId.isBlank()) {
            throw new BadRequestException("algoId is required");
        }
        return tradeClient.dcaPositionDetails(ALGO_TYPE_CONTRACT_DCA, algoId);
    }

    /** 某机器人的子订单（每笔加仓 / 止盈的成交明细）。 */
    public List<JsonNode> subOrders(String algoId) {
        if (algoId == null || algoId.isBlank()) {
            throw new BadRequestException("algoId is required");
        }
        return tradeClient.dcaSubOrders(ALGO_TYPE_CONTRACT_DCA, algoId, null);
    }

    // ------------------------------------------------------------------ 下单/停止

    /**
     * 预演：按策略参数 + 平台最小下单量算出将要提交的 contract_dca 请求体（不发送、不动钱）。
     *
     * <p>前端/运维可以先用它核对 pxSteps、volMult、tpPct、initOrdAmt 是否符合预期。</p>
     */
    public Map<String, Object> preview(String instId, Long strategyId, Double initOrdAmtOverride) {
        Plan plan = plan(instId, strategyId, initOrdAmtOverride, 1d);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instId", plan.instId());
        out.put("algoOrdType", ALGO_TYPE_CONTRACT_DCA);
        out.put("body", plan.body());
        out.put("params", plan.paramsMap());
        out.put("notice", plan.notice());
        return out;
    }

    /**
     * 真正创建官方合约马丁机器人；返回官方原始响应与推导出的参数快照。
     *
     * <p>首单金额被官方拒绝（典型表现：{@code okx trade error 1: } 且 sMsg 为空串）时，
     * 按 {@link #INIT_ORD_AMT_ESCALATIONS} 逐档抬高金额重试，避免整批因为「最小金额买不到 1 张」而中断。</p>
     */
    public Map<String, Object> create(String instId, Long strategyId, Double initOrdAmtOverride) {
        RuntimeException last = null;
        for (double escalation : INIT_ORD_AMT_ESCALATIONS) {
            Plan plan = plan(instId, strategyId, initOrdAmtOverride, escalation);
            log.info("创建官方合约马丁机器人 {} body={}", plan.instId(), plan.body());
            try {
                return describe(plan, tradeClient.createDcaBot(plan.body()));
            } catch (RuntimeException ex) {
                last = ex;
                log.warn("官方合约马丁机器人创建被拒（{}，首单保证金 {}U），抬高金额后重试：{}",
                        plan.instId(), plan.paramsMap().get("initOrdAmt"), ex.getMessage());
            }
        }
        throw last == null ? new BadRequestException("创建官方合约马丁机器人失败：" + instId) : last;
    }

    private Map<String, Object> describe(Plan plan, List<JsonNode> data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instId", plan.instId());
        out.put("algoOrdType", ALGO_TYPE_CONTRACT_DCA);
        out.put("params", plan.paramsMap());
        out.put("body", plan.body());
        out.put("data", data);
        out.put("notice", plan.notice());
        out.put("investmentUsd", plan.investmentUsd());
        out.put("notionalUsd", plan.notionalUsd());
        out.put("algoId", firstAlgoId(data));
        return out;
    }

    /** 原样透传创建请求（诊断/兼容官方后续字段用）；不做任何本地推导。 */
    public List<JsonNode> createRaw(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new BadRequestException("body is required");
        }
        Object algo = body.get("algoOrdType");
        if (algo == null || String.valueOf(algo).isBlank()) {
            body.put("algoOrdType", ALGO_TYPE_CONTRACT_DCA);
        }
        log.info("透传创建官方马丁机器人 body={}", body);
        return tradeClient.createDcaBot(body);
    }

    /** 停止官方合约马丁机器人。合约马丁必须同时给 instId。 */
    public Map<String, Object> stop(String algoId, String instId) {
        if (algoId == null || algoId.isBlank()) {
            throw new BadRequestException("algoId is required");
        }
        if (instId == null || instId.isBlank()) {
            throw new BadRequestException("instId is required（合约马丁停止必须带 instId）");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("algoId", algoId);
        body.put("instId", instId);
        body.put("algoOrdType", ALGO_TYPE_CONTRACT_DCA);
        log.info("停止官方合约马丁机器人 algoId={} instId={}", algoId, instId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("algoId", algoId);
        out.put("instId", instId);
        out.put("data", tradeClient.stopDcaBot(body));
        return out;
    }

    // ------------------------------------------------------------------ 请求体构造

    /** 一次下单所需的全部推导结果，便于同时返回给调用方做审计。 */
    public record Plan(String instId, Map<String, Object> body, Map<String, Object> paramsMap, String notice,
            double investmentUsd, double notionalUsd) {
    }

    /** 机器人总投入保证金：首单 + 各层加仓（volMult 递增）。 */
    static double investmentUsd(double initOrdAmt, double safetyOrdAmt, int maxSafetyOrds, double volMult) {
        double total = initOrdAmt;
        double amount = safetyOrdAmt;
        for (int i = 0; i < maxSafetyOrds; i++) {
            total += amount;
            amount *= volMult;
        }
        return total;
    }

    private Plan plan(String instId, Long strategyId, Double initOrdAmtOverride, double escalation) {
        String id = instId == null ? "" : instId.trim();
        if (id.isEmpty()) {
            throw new BadRequestException("instId is required");
        }
        MinOrderRow row = shadowRepository.findMinOrder(id);
        if (!ShadowEngine.usable(row)) {
            throw new BadRequestException("instId 不可交易或缺少最小下单量快照：" + id);
        }
        StrategyParams params = paramsOf(strategyId);
        boolean inverse = ShadowSizing.isInverse(row.ctValCcy());
        double ctVal = row.ctVal() == null ? 0d : row.ctVal();
        double minSz = row.minSz() == null ? 0d : row.minSz();
        double refPx = row.refPx() == null || row.refPx() <= 0d ? 0d : row.refPx();
        double perContractUsd = ShadowSizing.perContractUsd(ctVal, refPx, inverse);
        double minNotionalUsd = perContractUsd * Math.max(minSz, 0d);
        int lever = Math.max(1, params.leverage());
        // 合约马丁的金额字段是保证金：最小下单名义 / 杠杆。
        double minMarginUsd = minNotionalUsd / lever;
        double factor = Math.max(1d, escalation);
        double initOrdAmt = initOrdAmtOverride != null && initOrdAmtOverride > 0d
                ? Math.max(MIN_INIT_ORD_AMT_USD, round2(initOrdAmtOverride * factor))
                : Math.max(MIN_INIT_ORD_AMT_USD, round2(minMarginUsd * factor));
        double safetyOrdAmt = Math.max(MIN_INIT_ORD_AMT_USD, round2(initOrdAmt * Math.max(1d, params.layerScale())));
        int maxSafetyOrds = Math.max(0, Math.min(50, params.maxLayers() - 1));
        // 层距按本币波动决定（见 LayerStepPolicy）：固定的 3% 对 BTC 等于 6.7 倍小时波动（几天等不到第二层），
        // 对 1h 波动 3% 的小币只值 1 倍小时波动（几小时打满全部层位，满仓扛到强平）。
        LayerStepPolicy.Decision step = layerStep(id, params, lever);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("algoOrdType", ALGO_TYPE_CONTRACT_DCA);
        body.put("instId", id);
        body.put("direction", params.longSide() ? "long" : "short");
        body.put("lever", String.valueOf(lever));
        body.put("initOrdAmt", fmt(initOrdAmt));
        body.put("maxSafetyOrds", String.valueOf(maxSafetyOrds));
        if (maxSafetyOrds > 0) {
            body.put("safetyOrdAmt", fmt(safetyOrdAmt));
            body.put("pxSteps", fmtStep(step.stepPct() / 100d));
            body.put("pxStepsMult", fmt(PX_STEPS_MULT_DEFAULT));
            body.put("volMult", fmt(Math.max(1d, params.layerScale())));
        }
        body.put("tpPct", fmt(params.takeProfitPct() / 100d));
        if (params.stopLossPct() > 0d) {
            body.put("slPct", fmt(slPct(params)));
            body.put("slMode", "market");
        }
        // 官方 v5 新版要求 triggerParams 数组（扁平 triggerStrategy 会被拒：50014 Parameter triggerParams can not be empty）。
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("triggerAction", "start");
        trigger.put("triggerStrategy", "instant");
        body.put("triggerParams", List.of(trigger));
        body.put("tradeQuoteCcy", "USDT");

        Map<String, Object> paramsMap = new LinkedHashMap<>();
        paramsMap.put("side", params.side());
        paramsMap.put("leverage", lever);
        paramsMap.put("maxSafetyOrds", maxSafetyOrds);
        paramsMap.put("pxSteps", fmtStep(step.stepPct() / 100d));
        paramsMap.put("pxStepsMult", fmt(PX_STEPS_MULT_DEFAULT));
        paramsMap.put("layerStepSource", step.source());
        paramsMap.put("layerStepConfiguredPct", step.configuredStepPct());
        if (step.sigma1hPct() != null) {
            paramsMap.put("sigma1hPct", step.sigma1hPct());
        }
        if (step.stepsInSigma() != null) {
            paramsMap.put("stepsInSigma", step.stepsInSigma());
        }
        if (!step.warnings().isEmpty()) {
            paramsMap.put("layerStepWarnings", step.warnings());
        }
        paramsMap.put("volMult", fmt(Math.max(1d, params.layerScale())));
        paramsMap.put("tpPct", fmt(params.takeProfitPct() / 100d));
        paramsMap.put("slPct", fmt(slPct(params)));
        paramsMap.put("initOrdAmt", fmt(initOrdAmt));
        paramsMap.put("safetyOrdAmt", fmt(safetyOrdAmt));
        paramsMap.put("minSz", minSz);
        paramsMap.put("ctVal", ctVal);
        paramsMap.put("inverse", inverse);
        paramsMap.put("minNotionalUsd", round2(minNotionalUsd));

        double volMult = Math.max(1d, params.layerScale());
        double investmentUsd = investmentUsd(initOrdAmt, safetyOrdAmt, maxSafetyOrds, volMult);
        paramsMap.put("investmentUsd", round2(investmentUsd));
        paramsMap.put("notionalUsd", round2(investmentUsd * lever));

        String notice = "首单保证金 " + fmt(initOrdAmt) + "U（平台最小下单名义 " + fmt(minNotionalUsd)
                + "U / 杠杆 " + lever + "），加仓 " + maxSafetyOrds + " 层、每层 " + fmt(safetyOrdAmt)
                + "U，加仓间距 " + fmtStep(step.stepPct() / 100d) + "×" + PX_STEPS_MULT_DEFAULT
                + (LayerStepPolicy.SOURCE_SIGMA.equals(step.source())
                        ? "（按该币 1h 波动 " + fmt(step.sigma1hPct()) + "% 的 2 倍确定）"
                        : "（配置值，该币波动样本不足）")
                + "，止盈 " + fmt(params.takeProfitPct() / 100d) + "，止损 " + fmt(slPct(params))
                + "，机器人总投入保证金 " + fmt(investmentUsd) + "U"
                + (step.warnings().isEmpty() ? "" : "；注意：" + String.join("；", step.warnings()));
        return new Plan(id, body, paramsMap, notice, round2(investmentUsd), round2(investmentUsd * lever));
    }

    /**
     * 把本地「保证金百分比止损」折算成官方「价格百分比止损」。
     *
     * <p>官方 slPct 是价格相对均价的跌幅：实测 contract_dca（ALGO-USDT-SWAP，lever=3，slPct=0.2）
     * 建出来的 {@code slPx = 均价 × 0.80}，与杠杆无关。本地引擎的 {@code stopLossPct} 语义是
     * 「亏掉已用保证金的百分比」（{@code ShadowMath#stopPrice}：距离 = sl% × 保证金 / 币数量），
     * 折算成价格就是 {@code sl% / 杠杆}。lever=1 时两者相同，所以历史策略（全是 lev=1）不受影响；
     * lever>1 若不折算，真实机器人的止损会比回测宽整整一个杠杆倍数。</p>
     */
    /**
     * 取本币画像并决定层距；画像服务缺省或取不到时按配置值走（source=CONFIG）。
     *
     * <p>这里刻意吞掉画像异常：层距是「优化项」，读不到画像不应该让建仓直接失败。</p>
     */
    private LayerStepPolicy.Decision layerStep(String instId, StrategyParams params, int lever) {
        Double sigma1hPct = null;
        if (coinProfileService != null) {
            try {
                sigma1hPct = coinProfileService.latest(instId).map(CoinProfile::sigma1hPct).orElse(null);
            } catch (RuntimeException ex) {
                log.warn("读取 {} 的币种画像失败，层距沿用配置值：{}", instId, ex.toString());
            }
        }
        return LayerStepPolicy.decide(sigma1hPct, params.layerStepPct(), params.stopLossPct(), lever,
                params.maxLayers());
    }

    static double slPct(StrategyParams params) {
        double lever = Math.max(1d, params.leverage());
        return params.stopLossPct() / 100d / lever;
    }

    /** 官方 pxStepsMult 在本地策略参数里没有对应维度，固定 1.0（等距加仓）。 */
    static final double PX_STEPS_MULT_DEFAULT = 1d;

    private StrategyParams paramsOf(Long strategyId) {
        if (strategyId == null) {
            return shadowEngine.defaultParams();
        }
        return strategyRepository.find(strategyId)
                .map(row -> row.paramsJson())
                .filter(json -> json != null && !json.isBlank())
                .map(shadowEngine::paramsFromJson)
                .orElseGet(shadowEngine::defaultParams);
    }

    /** 从官方 create 响应里取第一个 algoId（形如 [{..,"algoId":"412...","sCode":"0"}]）。 */
    static String firstAlgoId(List<JsonNode> data) {
        if (data == null || data.isEmpty()) {
            return null;
        }
        JsonNode node = data.get(0);
        String algoId = node.path("algoId").asText("");
        return algoId.isBlank() ? null : algoId;
    }

    /**
     * 层距用百分数谁写：{@code pxSteps} 是「0.024 = 2.4%」，两位小数会把 2.4% 舍成 2%
     * （17% 的相对误差，足以让按波动算出的层距完全失效），所以这里保 4 位。
     */
    private static String fmtStep(double value) {
        double rounded = Math.round(value * 10000d) / 10000d;
        return java.math.BigDecimal.valueOf(rounded).stripTrailingZeros().toPlainString();
    }

    private static String fmt(double value) {
        double rounded = round2(value);
        if (rounded == Math.rint(rounded) && Math.abs(rounded) < 1e15) {
            return String.valueOf((long) rounded);
        }
        return java.math.BigDecimal.valueOf(rounded).stripTrailingZeros().toPlainString();
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 供自动寻优批量下单时复用的顺序：先算出 body 再逐个提交，便于统计失败而不是整批中断。 */
    public List<Map<String, Object>> previewBatch(List<String> instIds, Long strategyId, Double initOrdAmtOverride) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String instId : instIds) {
            out.add(preview(instId, strategyId, initOrdAmtOverride));
        }
        return out;
    }

    /** 小额 / 非法参数在下单前的自检：避免把明显非法的请求打到官方（官方会直接拒绝且浪费限速）。 */
    public void validate(List<String> instIds) {
        if (instIds == null || instIds.isEmpty()) {
            throw new BadRequestException("instIds is empty");
        }
        for (String instId : instIds) {
            if (instId == null || !instId.toUpperCase(Locale.ROOT).endsWith("-SWAP")) {
                throw new BadRequestException("仅支持合约（-SWAP）：" + instId);
            }
        }
    }
}
