package com.okexalpha.service.strategy;

import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.strategy.engine.BotMode;
import com.okexalpha.strategy.engine.OkxMartingaleV2;
import com.okexalpha.strategy.engine.ParamRanges;
import com.okexalpha.strategy.engine.ParamPresets;
import com.okexalpha.web.dto.BacktestRequest;
import com.okexalpha.web.dto.StrategyBacktestV2Request;
import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Application boundary for side-effect-free V2 previews and backtest runs. */
@Service
public class StrategyBacktestV2Service {
    private static final int RECONCILIATION_LOOKBACK_DAYS = 30;
    private static final int RECONCILIATION_LIMIT = 100;
    private final BacktestService backtestService;
    private final AccountService accountService;
    private final MartingaleBotService martingaleBotService;

    public StrategyBacktestV2Service() {
        this(null, null, null);
    }

    @Autowired
    public StrategyBacktestV2Service(BacktestService backtestService, AccountService accountService,
            MartingaleBotService martingaleBotService) {
        this.backtestService = backtestService;
        this.accountService = accountService;
        this.martingaleBotService = martingaleBotService;
    }

    public Map<String, Object> presets() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ParamPresets preset : ParamPresets.catalog()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", preset.key());
            item.put("label", preset.label());
            item.put("note", preset.note());
            item.put("ranges", preset.ranges());
            item.put("combos", preset.combos());
            item.put("bot", preset.bot().name());
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("presets", items);
        result.put("default", "balanced");
        return result;
    }

    public void validate(StrategyBacktestV2Request request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        String key = request.preset();
        if (key != null && !key.isBlank() && ParamPresets.byKey(key) == null) {
            throw new IllegalArgumentException("unknown preset: " + key);
        }
        positive(request.firstEntryPrice(), "firstEntryPrice");
        positive(request.pxStepsPct(), "pxStepsPct");
        positive(request.pxStepsMult(), "pxStepsMult");
        positive(request.firstOrderQty(), "firstOrderQty");
        positive(request.volumeMultiplier(), "volumeMultiplier");
        positive(request.lotSize(), "lotSize");
        positive(request.minQty(), "minQty");
        if (request.safetyOrderCount() != null
                && (request.safetyOrderCount() < 0 || request.safetyOrderCount() > 49)) {
            throw new IllegalArgumentException("safetyOrderCount must be between 0 and 49");
        }
        if (request.side() != null && !request.side().isBlank()
                && !"long".equalsIgnoreCase(request.side()) && !"short".equalsIgnoreCase(request.side())) {
            throw new IllegalArgumentException("side must be long or short");
        }
    }

    public Map<String, Object> preview(StrategyBacktestV2Request request) {
        validate(request);
        OkxMartingaleV2.Preview preview = OkxMartingaleV2.preview(new OkxMartingaleV2.Spec(
                value(request.firstEntryPrice(), 100d), !"short".equalsIgnoreCase(request.side()),
                value(request.pxStepsPct(), 1d), value(request.pxStepsMult(), 1d),
                value(request.safetyOrderCount(), 3), value(request.firstOrderQty(), 1d),
                value(request.volumeMultiplier(), 1.5d), value(request.lotSize(), 1d),
                value(request.minQty(), 1d)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instId", request.instId());
        result.put("calibration", preview.calibration());
        result.put("safetyOrderCount", preview.safetyOrderCount());
        result.put("orders", preview.orders());
        result.put("totalQuantity", preview.totalQuantity());
        result.put("furthestPrice", preview.furthestPrice());
        return result;
    }

    public Map<String, Object> submit(StrategyBacktestV2Request request) {
        validate(request);
        if (backtestService == null) {
            return unavailable("backtest");
        }
        long runId = backtestService.submit(toBacktestRequest(request));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", runId);
        result.put("status", "submitted");
        return result;
    }

    public Map<String, Object> runs(int limit, int offset) {
        if (backtestService == null) return unavailable("backtest");
        return backtestService.runs(Math.max(1, Math.min(limit, 200)), Math.max(0, offset));
    }

    public Map<String, Object> detail(long runId) {
        if (backtestService == null) return unavailable("backtest");
        return backtestService.detail(runId);
    }

    public Map<String, Object> reconciliationSummary(Long runId) {
        return reconciliationSummary(runId, null, null);
    }

    /**
     * 对账摘要：只返回交易所实际能覆盖的证据，并把未覆盖原因显式放进 gaps。
     * positions-history/fills 接口返回最近数月数据，这里按 instId 和最近 30 天再次收窄。
     */
    public Map<String, Object> reconciliationSummary(Long runId, String instId) {
        return reconciliationSummary(runId, instId, null);
    }

    /**
     * Returns the read-only account and bot evidence for one contract. A requested
     * algoId is honored so the UI can inspect a specific robot; when it is absent,
     * the first ongoing robot for the selected contract is used.
     */
    public Map<String, Object> reconciliationSummary(Long runId, String instId, String algoId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run", run(runId));
        result.put("account", account());
        result.put("bots", bots());
        Map<String, Object> evidence = marketEvidence(instId, algoId);
        result.put("marketEvidence", evidence);
        result.put("selectedAlgoId", evidence.get("selectedAlgoId"));
        result.put("botPosition", evidence.get("botPosition"));
        result.put("botCycles", evidence.get("botCycles"));
        Map<String, Object> reconciliation = new LinkedHashMap<>();
        reconciliation.put("status", evidence.getOrDefault("status", "unavailable"));
        reconciliation.put("runId", runId);
        reconciliation.put("instId", instId);
        reconciliation.put("checked", List.of("run", "account", "bots", "marketEvidence"));
        result.put("reconciliation", reconciliation);
        result.put("status", evidence.getOrDefault("status", "unavailable"));
        result.put("gaps", evidence.getOrDefault("gaps", List.of()));
        return result;
    }

    private Map<String, Object> marketEvidence(String instId) {
        return marketEvidence(instId, null);
    }

    private Map<String, Object> marketEvidence(String instId, String requestedAlgoId) {
        String normalizedInstId = instId == null || instId.isBlank() ? null : instId.trim();
        long sinceMs = System.currentTimeMillis() - RECONCILIATION_LOOKBACK_DAYS * 24L * 60L * 60L * 1000L;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instId", normalizedInstId);
        result.put("lookbackDays", RECONCILIATION_LOOKBACK_DAYS);
        result.put("sinceMs", sinceMs);
        result.put("fetchedAt", Instant.now().toString());
        List<String> gaps = new ArrayList<>();
        if (accountService == null) {
            result.put("status", "unavailable");
            gaps.add("account service unavailable");
            result.put("gaps", gaps);
            result.put("coverage", coverage(0, 0, 0, 0, 0, 0));
            return result;
        }

        Map<String, Object> positions = safeAccountQuery(() -> accountService.positions("SWAP"), "positions", gaps);
        Map<String, Object> history = safeAccountQuery(
                () -> accountService.positionsHistory("SWAP", RECONCILIATION_LIMIT), "positionsHistory", gaps);
        Map<String, Object> fills = safeAccountQuery(
                () -> accountService.fills("SWAP", RECONCILIATION_LIMIT), "fills", gaps);
        Map<String, Object> botResult = bots();

        List<Map<String, Object>> liveRows = instrumentRows(positions.get("items"), normalizedInstId);
        FilteredRows historyRows = recentRows(history.get("items"), normalizedInstId, sinceMs);
        FilteredRows fillRows = recentRows(fills.get("items"), normalizedInstId, sinceMs);
        List<JsonNode> botRows = instrumentBotRows(botResult.get("ongoing"), normalizedInstId);
        String selectedAlgoId = selectAlgoId(requestedAlgoId, botRows);
        List<JsonNode> botPositionRows = new ArrayList<>();
        List<JsonNode> botSubOrderRows = new ArrayList<>();
        if (martingaleBotService == null) {
            gaps.add("bot service unavailable");
        } else if (selectedAlgoId == null) {
            gaps.add("no ongoing bot matched the selected contract");
        } else {
            try {
                botPositionRows = martingaleBotService.positions(selectedAlgoId);
            } catch (RuntimeException ex) {
                gaps.add("bot positions query failed: " + ex.getClass().getSimpleName());
            }
            try {
                botSubOrderRows = martingaleBotService.subOrders(selectedAlgoId);
            } catch (RuntimeException ex) {
                gaps.add("bot subOrders query failed: " + ex.getClass().getSimpleName());
            }
        }
        List<Map<String, Object>> botCycles = groupBotCycles(botPositionRows, botSubOrderRows);

        result.put("livePositions", liveRows);
        result.put("recentHistory", historyRows.rows());
        result.put("recentFills", fillRows.rows());
        result.put("ongoingBotCandidates", botRows);
        result.put("selectedAlgoId", selectedAlgoId);
        result.put("botPositions", botPositionRows);
        result.put("botPosition", botPositionRows.isEmpty() ? null : botPositionRows.get(0));
        result.put("botCycles", botCycles);
        result.put("botCycleCount", botCycles.size());
        result.put("sources", Map.of(
                "positions", sourceSummary(positions, liveRows.size(), liveRows.size(), 0),
                "positionsHistory", sourceSummary(history, historyRows.sourceRows(), historyRows.rows().size(),
                        historyRows.timestampUnknown()),
                "fills", sourceSummary(fills, fillRows.sourceRows(), fillRows.rows().size(), fillRows.timestampUnknown())));
        result.put("coverage", coverage(liveRows.size(), historyRows.rows().size(), fillRows.rows().size(),
                botRows.size(), historyRows.timestampUnknown(), fillRows.timestampUnknown()));
        if (normalizedInstId == null) {
            gaps.add("instId not supplied; evidence was not narrowed to one contract");
        }
        if (historyRows.timestampUnknown() > 0 || fillRows.timestampUnknown() > 0) {
            gaps.add("some records had no usable timestamp and were retained as time-unknown evidence");
        }
        if (liveRows.isEmpty() && historyRows.rows().isEmpty() && fillRows.rows().isEmpty()) {
            gaps.add("no matching OKX rows were returned for the selected contract and 30-day window");
        }
        result.put("status", gaps.isEmpty() ? "available" : "partial");
        result.put("gaps", gaps);
        return result;
    }

    private static String selectAlgoId(String requestedAlgoId, List<JsonNode> candidates) {
        if (requestedAlgoId != null && !requestedAlgoId.isBlank()) return requestedAlgoId.trim();
        for (JsonNode candidate : candidates) {
            String algoId = candidate.path("algoId").asText(null);
            if (algoId == null || algoId.isBlank()) algoId = candidate.path("algoOrdId").asText(null);
            if (algoId != null && !algoId.isBlank()) return algoId;
        }
        return null;
    }

    private static List<Map<String, Object>> groupBotCycles(List<JsonNode> positions, List<JsonNode> subOrders) {
        String currentCycleId = null;
        for (JsonNode position : positions) {
            String value = position.path("curCycleId").asText(null);
            if (value != null && !value.isBlank()) {
                currentCycleId = value;
                break;
            }
        }
        Map<String, List<JsonNode>> grouped = new LinkedHashMap<>();
        for (JsonNode order : subOrders) {
            String cycleId = order.path("cycleId").asText(null);
            if (cycleId == null || cycleId.isBlank()) cycleId = "unknown";
            grouped.computeIfAbsent(cycleId, ignored -> new ArrayList<>()).add(order);
            if (currentCycleId == null && order.path("currentCycle").asBoolean(false)) currentCycleId = cycleId;
        }
        List<Map<String, Object>> cycles = new ArrayList<>();
        for (Map.Entry<String, List<JsonNode>> entry : grouped.entrySet()) {
            boolean current = currentCycleId != null && currentCycleId.equals(entry.getKey());
            Map<String, Object> cycle = new LinkedHashMap<>();
            cycle.put("cycleId", entry.getKey());
            cycle.put("current", current);
            cycle.put("ended", !current);
            cycle.put("orders", entry.getValue());
            cycles.add(cycle);
        }
        return cycles;
    }

    private Map<String, Object> safeAccountQuery(AccountQuery query, String source, List<String> gaps) {
        try {
            Map<String, Object> value = query.get();
            return value == null ? unavailable(source) : value;
        } catch (RuntimeException ex) {
            gaps.add(source + " query failed: " + ex.getClass().getSimpleName());
            return unavailable(source);
        }
    }

    private static Map<String, Object> sourceSummary(Map<String, Object> source, int sourceRows, int matchedRows,
            int timestampUnknown) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", Boolean.TRUE.equals(source.get("ok")));
        out.put("configured", source.get("configured"));
        out.put("sourceRows", sourceRows);
        out.put("matchedRows", matchedRows);
        out.put("timestampUnknown", timestampUnknown);
        if (source.get("error") != null) out.put("error", source.get("error"));
        return out;
    }

    private static Map<String, Object> coverage(int livePositions, int recentHistory, int recentFills,
            int ongoingBots, int historyTimestampUnknown, int fillTimestampUnknown) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("livePositions", livePositions);
        out.put("recentHistory", recentHistory);
        out.put("recentFills", recentFills);
        out.put("ongoingBotCandidates", ongoingBots);
        out.put("historyTimestampUnknown", historyTimestampUnknown);
        out.put("fillTimestampUnknown", fillTimestampUnknown);
        out.put("matchingBasis", "instId + OKX timestamps where available");
        return out;
    }

    private static List<Map<String, Object>> instrumentRows(Object value, String instId) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(value instanceof List<?> rows)) return out;
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map && matches(map.get("instId"), instId)) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, item) -> copy.put(String.valueOf(key), item));
                out.add(copy);
            }
        }
        return out;
    }

    private static FilteredRows recentRows(Object value, String instId, long sinceMs) {
        List<Map<String, Object>> out = new ArrayList<>();
        int sourceRows = 0;
        int timestampUnknown = 0;
        if (!(value instanceof List<?> rows)) return new FilteredRows(out, sourceRows, timestampUnknown);
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> map) || !matches(map.get("instId"), instId)) continue;
            sourceRows++;
            Long timestamp = timestampOf(map);
            if (timestamp == null) {
                timestampUnknown++;
            } else if (timestamp < sinceMs) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), item));
            out.add(copy);
        }
        return new FilteredRows(out, sourceRows, timestampUnknown);
    }

    private static List<JsonNode> instrumentBotRows(Object value, String instId) {
        List<JsonNode> out = new ArrayList<>();
        if (!(value instanceof List<?> rows)) return out;
        for (Object row : rows) {
            if (row instanceof JsonNode node && matches(node.path("instId").asText(null), instId)) out.add(node);
        }
        return out;
    }

    private static boolean matches(Object value, String instId) {
        return instId == null || (value != null && instId.equals(String.valueOf(value)));
    }

    private static Long timestampOf(Map<?, ?> row) {
        for (String field : List.of("fillTime", "uTime", "cTime", "ts")) {
            Object value = row.get(field);
            if (value == null || String.valueOf(value).isBlank()) continue;
            try { return Long.parseLong(String.valueOf(value)); }
            catch (NumberFormatException ignored) { try { return Instant.parse(String.valueOf(value)).toEpochMilli(); }
            catch (RuntimeException ignoredAgain) { return null; } }
        }
        return null;
    }

    @FunctionalInterface
    private interface AccountQuery { Map<String, Object> get(); }

    private record FilteredRows(List<Map<String, Object>> rows, int sourceRows, int timestampUnknown) { }

    private Map<String, Object> run(Long runId) {
        if (runId == null || backtestService == null) return unavailable("run");
        try { return backtestService.detail(runId); }
        catch (RuntimeException ex) { return unavailable("run"); }
    }

    private Map<String, Object> account() {
        if (accountService == null) return unavailable("account");
        try { return accountService.summary(); }
        catch (RuntimeException ex) { return unavailable("account"); }
    }

    private Map<String, Object> bots() {
        if (martingaleBotService == null) return unavailable("bots");
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("algoOrdType", MartingaleBotService.ALGO_TYPE_CONTRACT_DCA);
            result.put("ongoing", martingaleBotService.ongoing(MartingaleBotService.ALGO_TYPE_CONTRACT_DCA));
            return result;
        } catch (RuntimeException ex) { return unavailable("bots"); }
    }

    private BacktestRequest toBacktestRequest(StrategyBacktestV2Request request) {
        ParamPresets preset = ParamPresets.byKey(request.preset());
        if (preset == null) preset = ParamPresets.byKey("balanced");
        ParamRanges ranges = workbenchRanges(request, preset.ranges());
        List<String> instIds = request.instIds() == null || request.instIds().isEmpty()
                ? (request.instId() == null ? List.of() : List.of(request.instId())) : request.instIds();
        return new BacktestRequest(instIds, defaultString(request.bar(), "1H"), request.startMs(), request.endMs(),
                value(request.coinLimit(), 10), value(request.combos(), preset.combos()), value(request.topN(), 20),
                value(request.marginUsd(), 10d), value(request.accountCapitalUsd(), 1000d),
                value(request.maxHoldHours(), 72), value(request.fundingPer8hPct(), 0d), request.seed(),
                request.label(), request.strategyId(), ranges,
                request.minLotOnly() == null ? preset.bot() == BotMode.CONTRACT_DCA : request.minLotOnly(),
                defaultString(request.bot(), preset.bot().name()), value(request.pxStepsMult(), 1d));
    }

    /** 将工作台单组阶梯参数固定进寻优网格，保留预设提供的杠杆、止盈和止损范围。 */
    private static ParamRanges workbenchRanges(StrategyBacktestV2Request request, ParamRanges base) {
        ParamRanges.Range maxLayers = request.safetyOrderCount() == null ? base.maxLayers()
                : fixed(request.safetyOrderCount() + 1d, 1d);
        ParamRanges.Range step = request.pxStepsPct() == null ? base.layerStepPct()
                : fixed(request.pxStepsPct(), 0.1d);
        ParamRanges.Range scale = request.volumeMultiplier() == null ? base.layerScale()
                : fixed(request.volumeMultiplier(), 0.1d);
        List<String> sides = request.side() == null || request.side().isBlank()
                ? base.sides() : List.of(request.side().trim().toLowerCase());
        return new ParamRanges(base.leverage(), maxLayers, step, scale, base.takeProfitPct(), base.stopLossPct(), sides);
    }

    private static ParamRanges.Range fixed(double value, double step) {
        return new ParamRanges.Range(value, value, step);
    }

    private static Map<String, Object> unavailable(String section) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "unavailable");
        result.put("section", section);
        return result;
    }

    private static void positive(Double value, String name) {
        if (value != null && (!Double.isFinite(value) || value <= 0d)) {
            throw new IllegalArgumentException(name + " must be a finite number > 0");
        }
    }

    private static double value(Double value, double fallback) { return value == null ? fallback : value; }
    private static int value(Integer value, int fallback) { return value == null ? fallback : value; }
    private static String defaultString(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }
}
