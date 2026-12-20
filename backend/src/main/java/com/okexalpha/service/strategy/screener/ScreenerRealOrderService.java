package com.okexalpha.service.strategy.screener;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxTradeClient;
import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRealBotRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.ConflictException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.error.UnprocessableException;
import com.okexalpha.repository.EntrySignalRepository;
import com.okexalpha.repository.ScreenRealBotRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.health.DcaBotService;
import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.TradingGate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 选币筛选信号 → 真实 OKX contract_dca 马丁机器人：预览、逐条开单、批量开单。
 *
 * <p>安全边界（全部 fail-closed）：
 * <ol>
 *   <li>配置 real-enabled=false 时只给预览，不允许创建；</li>
 *   <li>必须通过 {@link TradingGate}（trading.enabled + mode 非 SHADOW + liveAllowed）；</li>
 *   <li>同信号、同合约、交易所已有马丁机器人、已有真实持仓，四种重复都拒绝；</li>
 *   <li>当日真实名义额度、同时存活机器人上限、单批上限三层限制；</li>
 *   <li>占位记录先落库（唯一索引）再调 OKX；创建失败落 FAILED，成功后才把信号置 TAKEN。</li>
 * </ol>
 */
@Service
public class ScreenerRealOrderService {

    private static final Logger log = LoggerFactory.getLogger(ScreenerRealOrderService.class);

    /** 真实下单审计原因：必须以 LIVE_ORDER 开头，TradingGate 的当日额度才统计得到。 */
    public static final String AUDIT_REASON = "LIVE_ORDER:SCREENER_BOT";

    public static final int HARD_MAX_ORDERS_PER_RUN = 10;
    private static final int PREVIEW_SCAN_LIMIT = 20;

    private final EntrySignalRepository signalRepository;
    private final ScreenRealBotRepository realBotRepository;
    private final ShadowRepository shadowRepository;
    private final StrategyRepository strategyRepository;
    private final MartingaleBotService botService;
    private final DcaBotService dcaBotService;
    private final TradingGate tradingGate;
    private final OkxTradeClient tradeClient;
    private final OkxProperties properties;
    private final ObjectMapper objectMapper;
    private final ScreenerRealSwitchService realSwitch;
    private final Clock clock;

    @Autowired
    public ScreenerRealOrderService(EntrySignalRepository signalRepository, ScreenRealBotRepository realBotRepository,
            ShadowRepository shadowRepository, StrategyRepository strategyRepository, MartingaleBotService botService,
            DcaBotService dcaBotService, TradingGate tradingGate, OkxTradeClient tradeClient,
            OkxProperties properties, ScreenerRealSwitchService realSwitch, ObjectMapper objectMapper) {
        this(signalRepository, realBotRepository, shadowRepository, strategyRepository, botService, dcaBotService,
                tradingGate, tradeClient, properties, realSwitch, objectMapper, Clock.systemUTC());
    }

    public ScreenerRealOrderService(EntrySignalRepository signalRepository, ScreenRealBotRepository realBotRepository,
            ShadowRepository shadowRepository, StrategyRepository strategyRepository, MartingaleBotService botService,
            DcaBotService dcaBotService, TradingGate tradingGate, OkxTradeClient tradeClient,
            OkxProperties properties, ScreenerRealSwitchService realSwitch, ObjectMapper objectMapper, Clock clock) {
        this.signalRepository = signalRepository;
        this.realBotRepository = realBotRepository;
        this.shadowRepository = shadowRepository;
        this.strategyRepository = strategyRepository;
        this.botService = botService;
        this.dcaBotService = dcaBotService;
        this.tradingGate = tradingGate;
        this.tradeClient = tradeClient;
        this.properties = properties;
        this.realSwitch = realSwitch;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** 页面顶部状态：真实开关、门禁、额度、存活机器人数量。 */
    public Map<String, Object> status() {
        OkxProperties.Strategy.Screener cfg = screenerConfig();
        OkxProperties.Strategy.Trading trading = tradingConfig();
        GateReport gate = tradingGate.evaluate();
        long dayStart = dayStartMs();
        double used = round2(safeRealNotional(dayStart));
        double cap = trading.maxDailyNotionalUsd();
        double remaining = cap > 0d ? Math.max(0d, round2(cap - used)) : -1d;
        boolean strategyValid = strategyValid(cfg);
        boolean realEnabled = realSwitch.effective(cfg.realEnabled());
        Map<String, Object> switchStatus = realSwitch.status();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("realEnabled", realEnabled);
        out.put("realEnabledConfigured", cfg.realEnabled());
        out.put("realEnabledOverride", switchStatus.get("override"));
        out.put("realEnabledSource", switchStatus.get("source"));
        out.put("confirmPhrase", ScreenerRealSwitchService.CONFIRM_ENABLE);
        if (switchStatus.containsKey("updatedAt")) out.put("updatedAt", switchStatus.get("updatedAt"));
        if (switchStatus.containsKey("updatedBy")) out.put("updatedBy", switchStatus.get("updatedBy"));
        if (switchStatus.containsKey("persistError")) out.put("persistError", switchStatus.get("persistError"));
        out.put("tradingEnabled", trading.enabled());
        out.put("mode", gate.mode());
        out.put("liveAllowed", gate.liveAllowed());
        out.put("blockers", gate.blockers());
        out.put("ready", realEnabled && gate.liveAllowed() && strategyValid);
        out.put("strategyValid", strategyValid);
        out.put("realStrategyId", cfg.realStrategyId());
        out.put("realInitOrdAmtUsd", cfg.realInitOrdAmtUsd());
        out.put("maxOrdersPerRun", effectiveRunLimit(cfg, null));
        out.put("maxOpenOrders", cfg.realMaxOpenOrders());
        out.put("dailyCapUsd", cap);
        out.put("usedTodayUsd", used);
        out.put("remainingTodayUsd", remaining);
        out.put("activeOrders", realBotRepository.countActive());
        out.put("claimedOrders", realBotRepository.countClaimed());
        out.put("note", realEnabled ? "真实开单已启用；下单前仍需通过实盘门禁"
                : (realSwitch.override() != null && !realSwitch.override()
                        ? "真实开单已由页面手动关闭；不会新建真实订单"
                        : "真实开单未启用（real-enabled=false）"));
        return out;
    }

    /** 页面手动开启/关闭真实开单开关：持久化到 okx_runtime_setting（重启保持），开启必须带确认口令。 */
    public Map<String, Object> setRealEnabled(Boolean enabled, String actor, String confirm) {
        if (enabled == null) {
            throw new BadRequestException("enabled 必须是 true 或 false");
        }
        realSwitch.setEnabled(enabled, actor, confirm);
        return status();
    }

    public Map<String, Object> previewOne(long signalId, Double initOrdAmtOverride) {
        EntrySignalRow signal = requireSignal(signalId);
        Context ctx = context();
        Eval eval = evaluate(signal, ctx, initOrdAmtOverride, ctx.remainingUsd(), ctx.activeCount());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signal", signalView(signal));
        out.put("item", itemView(signal, eval, realBotRepository.latestBySignalIds(List.of(signalId)).get(signalId)));
        out.put("status", statusFrom(ctx));
        return out;
    }

    public Map<String, Object> previewBatch(Long snapshotId, List<Long> signalIds, Integer limit,
            Double initOrdAmtOverride) {
        int scan = clamp(limit == null ? PREVIEW_SCAN_LIMIT : limit, 1, PREVIEW_SCAN_LIMIT);
        List<EntrySignalRow> signals = resolveSignals(snapshotId, signalIds, scan);
        Context ctx = context();
        Map<Long, ScreenRealBotRow> latest = realBotRepository.latestBySignalIds(
                signals.stream().map(EntrySignalRow::id).toList());
        List<Map<String, Object>> items = new ArrayList<>();
        double plannedRemaining = ctx.remainingUsd();
        long plannedActive = ctx.activeCount();
        for (EntrySignalRow signal : signals) {
            Eval eval = evaluate(signal, ctx, initOrdAmtOverride, plannedRemaining, plannedActive);
            items.add(itemView(signal, eval, latest.get(signal.id())));
            if (eval.eligible()) {
                if (Double.isFinite(plannedRemaining)) {
                    plannedRemaining = Math.max(0d, plannedRemaining - eval.notionalUsd());
                }
                plannedActive++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshotId", snapshotId);
        out.put("items", items);
        out.put("count", items.size());
        out.put("eligibleCount", items.stream().filter(i -> Boolean.TRUE.equals(i.get("eligible"))).count());
        out.put("status", statusFrom(ctx));
        return out;
    }

    /** 单条真实开单：先完整预检，再把占位记录落库，最后才调 OKX。 */
    public Map<String, Object> take(long signalId, Double initOrdAmtOverride) {
        if (signalId <= 0L) {
            throw new UnprocessableException("signalId is required");
        }
        EntrySignalRow signal = requireSignal(signalId);
        Context ctx = context();
        Eval eval = evaluate(signal, ctx, initOrdAmtOverride, ctx.remainingUsd(), ctx.activeCount());
        if (!eval.eligible()) {
            throw new ConflictException(String.join("；", eval.reasons()));
        }
        return createOne(signal, ctx, eval, initOrdAmtOverride);
    }

    /** 批量真实开单：按 rank 顺序逐条做完整预检，单条失败不阻止后面的币。 */
    public Map<String, Object> batch(Long snapshotId, Integer limit, Double initOrdAmtOverride) {
        OkxProperties.Strategy.Screener cfg = screenerConfig();
        int max = effectiveRunLimit(cfg, limit);
        List<EntrySignalRow> signals = resolveSignals(snapshotId, null, Math.max(max * 3, PREVIEW_SCAN_LIMIT));
        Context ctx = context();
        List<Map<String, Object>> created = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        double plannedRemaining = ctx.remainingUsd();
        long plannedActive = ctx.activeCount();
        for (EntrySignalRow signal : signals) {
            if (created.size() >= max) {
                skipped.add(skipView(signal, List.of("超过本批上限 " + max + " 条")));
                continue;
            }
            Eval eval = evaluate(signal, ctx, initOrdAmtOverride, plannedRemaining, plannedActive);
            if (!eval.eligible()) {
                skipped.add(itemView(signal, eval, realBotRepository.latestBySignalIds(List.of(signal.id())).get(signal.id())));
                continue;
            }
            try {
                Map<String, Object> result = createOne(signal, ctx, eval, initOrdAmtOverride);
                created.add(result);
                if (Double.isFinite(plannedRemaining)) {
                    plannedRemaining = Math.max(0d, plannedRemaining - eval.notionalUsd());
                }
                plannedActive++;
            } catch (RuntimeException e) {
                log.warn("screener: 批量真实开单失败 signal={} instId={}：{}", signal.id(), signal.instId(), e.getMessage());
                Map<String, Object> item = skipView(signal, List.of(e.getMessage() == null ? e.toString() : e.getMessage()));
                item.put("stage", "create");
                failed.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshotId", snapshotId);
        out.put("requestedLimit", max);
        out.put("created", created);
        out.put("skipped", skipped);
        out.put("failed", failed);
        out.put("createdCount", created.size());
        out.put("status", statusFrom(ctx));
        return out;
    }

    public List<Map<String, Object>> recentOrders(int limit) {
        int size = clamp(limit, 1, 100);
        return realBotRepository.latest(size).stream().map(ScreenerRealOrderService::rowView).toList();
    }

    /** 给 /signals 列表附上每条信号最近一次真实开单尝试（含失败）。 */
    public List<Map<String, Object>> decorate(List<EntrySignalRow> rows) {
        List<Long> ids = rows.stream().map(EntrySignalRow::id).toList();
        Map<Long, ScreenRealBotRow> latest = realBotRepository.latestBySignalIds(ids);
        List<Map<String, Object>> out = new ArrayList<>();
        for (EntrySignalRow row : rows) {
            Map<String, Object> view = signalView(row);
            ScreenRealBotRow real = latest.get(row.id());
            view.put("realBot", real == null ? null : rowView(real));
            out.add(view);
        }
        return out;
    }

    // ------------------------------------------------------------------ 预检

    private Eval evaluate(EntrySignalRow signal, Context ctx, Double initOrdAmtOverride, double plannedRemaining,
            long plannedActive) {
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!EntrySignalRow.PENDING.equals(signal.status())) {
            reasons.add("信号状态为 " + signal.status() + "，不能再开真实单");
        }
        if (!ctx.strategyValid()) {
            reasons.add("配置的 real-strategy-id=" + ctx.cfg().realStrategyId() + " 不存在");
        }
        if (!ctx.realEnabled()) {
            reasons.add(realSwitch.override() != null && !realSwitch.override()
                    ? "选币真实开单未启用（页面手动开关已关闭）"
                    : "选币真实开单未启用（okx.strategy.screener.real-enabled=false）");
        }
        if (!ctx.gate().liveAllowed()) {
            reasons.add("实盘门禁未通过：" + String.join("；", ctx.gate().blockers()));
        }
        for (String err : ctx.exchangeErrors()) {
            reasons.add("无法校验交易所现状：" + err);
        }
        if (ctx.cfg().realMaxOpenOrders() > 0 && plannedActive >= ctx.cfg().realMaxOpenOrders()) {
            reasons.add("真实马丁机器人已达上限 " + plannedActive + "/" + ctx.cfg().realMaxOpenOrders());
        }
        realBotRepository.findActiveBySignalId(signal.id()).ifPresent(row -> reasons.add(
                "该信号已有真实开单记录（" + row.status() + (row.algoId() == null ? "" : "，algoId=" + row.algoId()) + "）"));
        realBotRepository.findActiveByInst(signal.instId()).ifPresent(row -> reasons.add(
                "该合约已有真实马丁机器人（algoId=" + row.algoId() + "）"));
        if (ctx.ongoingInsts().contains(signal.instId())) {
            reasons.add("交易所已有该合约的合约马丁机器人在运行");
        }
        if (ctx.positionInsts().contains(signal.instId())) {
            reasons.add("该合约已有真实持仓");
        }

        Map<String, Object> preview = null;
        double init = 0d;
        double safety = 0d;
        double investment = 0d;
        double notional = 0d;
        if (ctx.strategyValid()) {
            try {
                Double override = effectiveInit(initOrdAmtOverride, ctx.cfg());
                preview = botService.preview(signal.instId(), ctx.cfg().realStrategyId(), override);
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) preview.get("params");
                init = number(params.get("initOrdAmt"), 0d);
                safety = number(params.get("safetyOrdAmt"), 0d);
                investment = number(params.get("investmentUsd"), 0d);
                notional = number(params.get("notionalUsd"), 0d);
                String side = text(params.get("side"));
                if (side != null && signal.side() != null && !side.equalsIgnoreCase(signal.side())) {
                    reasons.add("策略方向 " + side + " 与信号方向 " + signal.side() + " 不一致");
                }
                Object layerWarnings = params.get("layerStepWarnings");
                if (layerWarnings instanceof List<?> list) {
                    for (Object item : list) {
                        warnings.add(String.valueOf(item));
                    }
                }
                if (ctx.dailyCapUsd() > 0d && notional > plannedRemaining + 1e-9) {
                    reasons.add("超出当日真实下单名义额度：剩余 " + round2(plannedRemaining) + "U，本笔 "
                            + round2(notional) + "U");
                }
                if (ctx.gate().liveAllowed() && preview.get("body") instanceof Map<?, ?> body) {
                    GateReport orderGate = tradingGate.evaluate(new TradingGate.OrderIntent(signal.instId(),
                            number(params.get("minSz"), 0d), notional, investment));
                    if (!orderGate.liveAllowed()) {
                        reasons.add("本笔资金门禁未通过：" + String.join("；", orderGate.blockers()));
                    }
                }
                Object directionGate = preview.get("directionGate");
                if (directionGate instanceof Map<?, ?> gateMap && Boolean.FALSE.equals(gateMap.get("allowed"))) {
                    reasons.add("方向确认未通过：" + gateMap.get("reason"));
                }
            } catch (RuntimeException e) {
                reasons.add("预检失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        List<String> uniqueReasons = new ArrayList<>(new LinkedHashSet<>(reasons));
        return new Eval(uniqueReasons, warnings, preview, init, safety, investment, notional);
    }

    // ------------------------------------------------------------------ 创建

    private Map<String, Object> createOne(EntrySignalRow signal, Context ctx, Eval eval, Double initOrdAmtOverride) {
        if (!realSwitch.effective(ctx.cfg().realEnabled())) {
            throw new ConflictException("选币真实开单未启用（real-enabled=false），已阻止下单");
        }
        long now = clock.millis();
        double used = safeRealNotional(dayStartMs());
        if (ctx.dailyCapUsd() > 0d && used + eval.notionalUsd() > ctx.dailyCapUsd() + 1e-9) {
            throw new ConflictException("超出当日真实下单名义额度：已用 " + round2(used) + "U + 本笔 "
                    + round2(eval.notionalUsd()) + "U > 上限 " + round2(ctx.dailyCapUsd()) + "U");
        }
        long live = realBotRepository.countActive() + realBotRepository.countClaimed();
        if (ctx.cfg().realMaxOpenOrders() > 0 && live >= ctx.cfg().realMaxOpenOrders()) {
            throw new ConflictException("真实马丁机器人已达上限 " + live + "/" + ctx.cfg().realMaxOpenOrders());
        }
        long rowId;
        try {
            rowId = realBotRepository.insertClaim(signal.id(), signal.snapshotId(), signal.instId(), signal.side(), now);
        } catch (DuplicateKeyException e) {
            throw new ConflictException("该信号或该合约已有并发真实开单请求，请刷新后重试");
        }
        String paramsJson = json(eval.preview() == null ? null : eval.preview().get("params"));
        String bodyJson = json(eval.preview() == null ? null : eval.preview().get("body"));
        String gateJson = json(gateView(ctx.gate()));
        try {
            Map<String, Object> result = dcaBotService.create(signal.instId(), ctx.cfg().realStrategyId(),
                    effectiveInit(initOrdAmtOverride, ctx.cfg()));
            String algoId = text(result.get("algoId"));
            double investment = number(result.get("investmentUsd"), eval.investmentUsd());
            double notional = number(result.get("notionalUsd"), eval.notionalUsd());
            realBotRepository.markCreated(rowId, algoId, ctx.cfg().realStrategyId(), eval.initOrdAmt(),
                    eval.safetyOrdAmt(), investment, notional, paramsJson, bodyJson, gateJson, clock.millis());
            int marked = signalRepository.markTakenReal(signal.id());
            if (marked == 0) {
                log.error("screener: 真实马丁已创建但信号 {} 未能置 TAKEN（并发改动？）algoId={}", signal.id(), algoId);
            }
            audit(signal, eval, ctx, now);
            log.info("screener: 真实马丁已创建 signal={} instId={} algoId={} 投入={}U 名义={}U",
                    signal.id(), signal.instId(), algoId, investment, notional);
            if (algoId == null || algoId.isBlank()) {
                log.warn("screener: 真实马丁创建返回体没有 algoId，已按 CREATED 记录但无法给出机器人 id signal={}", signal.id());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("signal", signalView(signalRepository.findById(signal.id()).orElse(signal)));
            out.put("algoId", algoId);
            out.put("instId", signal.instId());
            out.put("params", eval.preview() == null ? null : eval.preview().get("params"));
            out.put("investmentUsd", round2(investment));
            out.put("notionalUsd", round2(notional));
            out.put("notice", algoId == null || algoId.isBlank()
                    ? "机器人已创建，但官方响应没有 algoId；请到交易所核对"
                    : "真实马丁机器人已创建，algoId=" + algoId);
            return out;
        } catch (RuntimeException e) {
            realBotRepository.markFailed(rowId, e.getMessage() == null ? e.toString() : e.getMessage(),
                    paramsJson, bodyJson, gateJson, clock.millis());
            throw e;
        }
    }

    private void audit(EntrySignalRow signal, Eval eval, Context ctx, long now) {
        try {
            String side = "SHORT".equalsIgnoreCase(signal.side()) ? "sell" : "buy";
            double minSz = eval.preview() == null ? 0d : number(((Map<?, ?>) eval.preview().get("params")).get("minSz"), 0d);
            shadowRepository.insertOrder(ctx.cfg().realStrategyId(), signal.instId(), side, "market", minSz,
                    signal.priceAtSignal() == null ? 0d : signal.priceAtSignal(), eval.notionalUsd(), "FILLED",
                    AUDIT_REASON, signal.signalTsMs());
        } catch (RuntimeException e) {
            log.warn("screener: 真实马丁已创建但审计流水写入失败 signal={} instId={}：{}", signal.id(),
                    signal.instId(), e.toString());
        }
    }

    // ------------------------------------------------------------------ 上下文

    private Context context() {
        OkxProperties.Strategy.Screener cfg = screenerConfig();
        OkxProperties.Strategy.Trading trading = tradingConfig();
        GateReport gate = tradingGate.evaluate();
        long dayStart = dayStartMs();
        double cap = trading.maxDailyNotionalUsd();
        double used = safeRealNotional(dayStart);
        double remaining = cap > 0d ? Math.max(0d, round2(cap - used)) : Double.POSITIVE_INFINITY;
        Set<String> ongoing = new LinkedHashSet<>();
        Set<String> positions = new LinkedHashSet<>();
        List<String> exchangeErrors = new ArrayList<>();
        try {
            for (JsonNode node : botService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA)) {
                String instId = text(node.path("instId").asString());
                if (instId != null && !instId.isBlank()) {
                    ongoing.add(instId);
                }
            }
        } catch (RuntimeException e) {
            exchangeErrors.add("读取进行中的马丁机器人失败：" + shortMessage(e));
        }
        try {
            for (JsonNode node : tradeClient.positions("SWAP")) {
                String instId = text(node.path("instId").asString());
                double pos = number(node.path("pos").asString(), 0d);
                if (instId != null && !instId.isBlank() && Math.abs(pos) > 1e-12) {
                    positions.add(instId);
                }
            }
        } catch (RuntimeException e) {
            exchangeErrors.add("读取真实持仓失败：" + shortMessage(e));
        }
        boolean strategyValid = strategyValid(cfg);
        boolean realEnabled = realSwitch.effective(cfg.realEnabled());
        return new Context(cfg, trading, gate, ongoing, positions, exchangeErrors, used, cap, remaining,
                realBotRepository.countActive(), realBotRepository.countClaimed(), strategyValid, realEnabled);
    }

    private boolean strategyValid(OkxProperties.Strategy.Screener cfg) {
        if (cfg.realStrategyId() == null) {
            return true;
        }
        return strategyRepository.find(cfg.realStrategyId()).isPresent();
    }

    private List<EntrySignalRow> resolveSignals(Long snapshotId, List<Long> signalIds, int limit) {
        signalRepository.expireOverdue(clock.millis());
        if (signalIds != null && !signalIds.isEmpty()) {
            List<EntrySignalRow> out = new ArrayList<>();
            for (Long id : signalIds) {
                if (id != null && id > 0L) {
                    signalRepository.findById(id).ifPresent(out::add);
                }
            }
            return out;
        }
        if (snapshotId != null) {
            return signalRepository.findPendingBySnapshot(snapshotId, limit);
        }
        return signalRepository.recent(EntrySignalRow.PENDING, limit);
    }

    private EntrySignalRow requireSignal(long id) {
        signalRepository.expireOverdue(clock.millis());
        return signalRepository.findById(id).orElseThrow(() -> new NotFoundException("entry signal " + id + " not found"));
    }

    private Map<String, Object> itemView(EntrySignalRow signal, Eval eval, ScreenRealBotRow real) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signalId", signal.id());
        out.put("snapshotId", signal.snapshotId());
        out.put("instId", signal.instId());
        out.put("side", signal.side());
        out.put("rank", signal.rank());
        out.put("status", signal.status());
        out.put("eligible", eval.eligible());
        out.put("reasons", eval.reasons());
        out.put("warnings", eval.warnings());
        out.put("preview", eval.preview());
        out.put("realBot", real == null ? null : rowView(real));
        return out;
    }

    private static Map<String, Object> skipView(EntrySignalRow signal, List<String> reasons) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signalId", signal.id());
        out.put("instId", signal.instId());
        out.put("side", signal.side());
        out.put("eligible", false);
        out.put("reasons", reasons);
        return out;
    }

    private static Map<String, Object> signalView(EntrySignalRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("snapshotId", row.snapshotId());
        out.put("instId", row.instId());
        out.put("side", row.side());
        out.put("status", row.status());
        out.put("rule", row.rule());
        out.put("score", row.score());
        out.put("rank", row.rank());
        out.put("priceAtSignal", row.priceAtSignal());
        out.put("rejectReason", row.rejectReason());
        out.put("shadowPositionId", row.shadowPositionId());
        out.put("signalTsMs", row.signalTsMs());
        out.put("ttlMs", row.ttlMs());
        return out;
    }

    private static Map<String, Object> rowView(ScreenRealBotRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("signalId", row.signalId());
        out.put("instId", row.instId());
        out.put("side", row.side());
        out.put("status", row.status());
        out.put("algoId", row.algoId());
        out.put("strategyId", row.strategyId());
        out.put("initOrdAmt", row.initOrdAmt());
        out.put("safetyOrdAmt", row.safetyOrdAmt());
        out.put("investmentUsd", row.investmentUsd());
        out.put("notionalUsd", row.notionalUsd());
        out.put("error", row.error());
        out.put("createdAtMs", row.createdAtMs());
        out.put("updatedAtMs", row.updatedAtMs());
        return out;
    }

    private static Map<String, Object> gateView(GateReport gate) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", gate.mode());
        out.put("liveAllowed", gate.liveAllowed());
        out.put("blockers", gate.blockers());
        out.put("caps", gate.caps());
        return out;
    }

    private Map<String, Object> statusFrom(Context ctx) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("realEnabled", ctx.realEnabled());
        out.put("realEnabledConfigured", ctx.cfg().realEnabled());
        out.put("realEnabledOverride", realSwitch.override());
        out.put("realEnabledSource", realSwitch.source());
        out.put("confirmPhrase", ScreenerRealSwitchService.CONFIRM_ENABLE);
        out.put("liveAllowed", ctx.gate().liveAllowed());
        out.put("mode", ctx.gate().mode());
        out.put("blockers", ctx.gate().blockers());
        out.put("dailyCapUsd", ctx.dailyCapUsd());
        out.put("usedTodayUsd", round2(ctx.usedTodayUsd()));
        out.put("remainingTodayUsd", Double.isFinite(ctx.remainingUsd()) ? round2(ctx.remainingUsd()) : -1d);
        out.put("maxOrdersPerRun", ctx.cfg().realMaxOrdersPerRun());
        out.put("maxOpenOrders", ctx.cfg().realMaxOpenOrders());
        out.put("activeOrders", ctx.activeCount());
        out.put("claimedOrders", ctx.claimedCount());
        return out;
    }

    private OkxProperties.Strategy.Screener screenerConfig() {
        OkxProperties.Strategy strategy = properties == null ? null : properties.strategy();
        OkxProperties.Strategy.Screener cfg = strategy == null ? null : strategy.screener();
        if (cfg == null) {
            throw new IllegalStateException("okx.strategy.screener 配置缺失");
        }
        return cfg;
    }

    private OkxProperties.Strategy.Trading tradingConfig() {
        OkxProperties.Strategy strategy = properties == null ? null : properties.strategy();
        OkxProperties.Strategy.Trading trading = strategy == null ? null : strategy.trading();
        if (trading == null) {
            throw new IllegalStateException("okx.strategy.trading 配置缺失");
        }
        return trading;
    }

    private static int effectiveRunLimit(OkxProperties.Strategy.Screener cfg, Integer requested) {
        int configured = cfg.realMaxOrdersPerRun() <= 0 ? 1 : cfg.realMaxOrdersPerRun();
        int value = requested == null || requested <= 0 ? configured : requested;
        return clamp(value, 1, HARD_MAX_ORDERS_PER_RUN);
    }

    private static Double effectiveInit(Double override, OkxProperties.Strategy.Screener cfg) {
        if (override != null && override > 0d) {
            return override;
        }
        return cfg.realInitOrdAmtUsd() > 0d ? cfg.realInitOrdAmtUsd() : null;
    }

    private double safeRealNotional(long sinceMs) {
        try {
            return shadowRepository.realNotionalSince(sinceMs);
        } catch (RuntimeException e) {
            log.warn("screener: 读取当日真实名义失败，按 0 继续：{}", e.toString());
            return 0d;
        }
    }

    private long dayStartMs() {
        return clock.instant().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC)
                .toInstant().toEpochMilli();
    }

    private String json(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (RuntimeException e) {
            log.warn("screener: 序列化参数失败：{}", e.toString());
            return null;
        }
    }

    private static String shortMessage(RuntimeException e) {
        String msg = e.getMessage();
        return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value != null) {
            try {
                return Double.parseDouble(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private record Eval(List<String> reasons, List<String> warnings, Map<String, Object> preview,
            double initOrdAmt, double safetyOrdAmt, double investmentUsd, double notionalUsd) {
        boolean eligible() {
            return reasons.isEmpty();
        }
    }

    private record Context(OkxProperties.Strategy.Screener cfg, OkxProperties.Strategy.Trading trading,
            GateReport gate, Set<String> ongoingInsts, Set<String> positionInsts, List<String> exchangeErrors,
            double usedTodayUsd, double dailyCapUsd, double remainingUsd, long activeCount, long claimedCount,
            boolean strategyValid, boolean realEnabled) {
        long activeCountTotal() {
            return activeCount + claimedCount;
        }
    }
}
