package com.okexalpha.service.strategy.shadow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.domain.AutopilotRunRow;
import com.okexalpha.domain.HealthCheckRow;
import com.okexalpha.domain.MinOrderRow;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowOrderRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.repository.AutopilotRepository;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.ShadowRepository;
import com.okexalpha.repository.StrategyRepository;
import com.okexalpha.repository.StrategyRepository.StrategyRow;
import com.okexalpha.strategy.engine.StrategyParams;
import com.okexalpha.web.dto.ShadowOpenRequest;

import tools.jackson.databind.JsonNode;

/** 影子订单 / 持仓 / 组合 / 健康度的查询与手动操作（阶段 C / P2、P3 的只读与运维面）。 */
@Service
public class ShadowQueryService {

    private final ShadowRepository repository;
    private final ShadowEngine shadowEngine;
    private final HealthCheckEngine healthCheckEngine;
    private final OkxApiClient client;
    private final StrategyRepository strategyRepository;
    private final BacktestRepository backtestRepository;
    private final AutopilotRepository autopilotRepository;

    public ShadowQueryService(ShadowRepository repository, ShadowEngine shadowEngine,
            HealthCheckEngine healthCheckEngine, OkxApiClient client, StrategyRepository strategyRepository,
            BacktestRepository backtestRepository, AutopilotRepository autopilotRepository) {
        this.repository = repository;
        this.shadowEngine = shadowEngine;
        this.healthCheckEngine = healthCheckEngine;
        this.client = client;
        this.strategyRepository = strategyRepository;
        this.backtestRepository = backtestRepository;
        this.autopilotRepository = autopilotRepository;
    }

    public List<ShadowPositionRow> positions(String status, int limit, int offset) {
        return repository.positions(status, limit, offset);
    }

    public List<ShadowOrderRow> orders(String status, String instId, int limit, int offset) {
        return repository.orders(status, instId, limit, offset);
    }

    public List<PortfolioSnapshotRow> portfolio(int limit, int offset) {
        return repository.portfolio(limit, offset);
    }

    private static double round2(double value) {
        return Math.round(value * 100d) / 100d;
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        // 账本累计盈亏（CLOSED 行=已实现，OPEN 行=浮动）；null 只可能来自 mock/异常，回落 EMPTY
        ShadowRepository.PnlSummary pnl = repository.pnlSummary();
        if (pnl == null) {
            pnl = ShadowRepository.PnlSummary.EMPTY;
        }
        out.put("openPositions", repository.countOpenPositions());
        out.put("realizedPnlUsd", pnl.realizedPnlUsd());
        out.put("unrealizedPnlUsd", pnl.unrealizedPnlUsd());
        out.put("totalPnlUsd", pnl.totalPnlUsd());
        out.put("closedPositions", pnl.closedPositions());
        out.put("strategies", shadowEngine.activeStrategies().size());
        out.put("lastTickAtMs", shadowEngine.lastTickAtMs());
        out.put("lastTickDurationMs", shadowEngine.lastTickDurationMs());
        out.put("lastTickNote", shadowEngine.lastNote());
        out.put("lastHealthCheckAtMs", healthCheckEngine.lastCheckAtMs());
        out.put("lastHealthSummary", healthCheckEngine.lastSummary());
        out.put("latestPortfolio", repository.latestPortfolio());
        out.put("latestHealth", repository.latestHealthChecks());
        return out;
    }

    public ShadowEngine.TickResult tick() {
        return shadowEngine.tick();
    }

    /**
     * 手动平掉一个影子持仓：走引擎的 {@link ShadowEngine#forceClose}，手续费、资金费与订单流水与自动平仓同一口径。
     */
    public Map<String, Object> closePosition(long id) {
        ShadowPositionRow pos = repository.findPosition(id);
        if (pos == null) {
            throw new NotFoundException("shadow position not found: " + id);
        }
        if (!"OPEN".equals(pos.status())) {
            throw new BadRequestException("shadow position " + id + " is not OPEN");
        }
        Double price = enginePrice(pos.instId());
        if (price == null) {
            throw new BadRequestException("no mark price for " + pos.instId()
                    + "; run POST /api/v1/strategy/shadow/tick first");
        }
        boolean closed = shadowEngine.forceClose(pos, paramsOf(pos.strategyId()), CloseReasons.MANUAL_CLOSE, price);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("instId", pos.instId());
        out.put("closed", closed);
        out.put("exitPx", price);
        out.put("unrealizedPnl", pos.unrealizedPnl() == null ? 0d : pos.unrealizedPnl());
        if (!closed) {
            out.put("notice", "该持仓未能换算币数量（张数/合约乘数缺失），已跳过，请检查 okx_min_order 快照");
        }
        return out;
    }

    /**
     * 批量平掉当前<b>全部</b>影子持仓。
     *
     * <p>影子账本与真实账户资金解耦后，账本里堆着的仓位只用于复盘，可以随时清空重来。逐笔走引擎平仓口径
     * （含手续费/资金费/订单流水），拿不到最新价的币计入 skipped 而不写脏数据。</p>
     */
    public Map<String, Object> closeAllPositions() {
        List<ShadowPositionRow> open = repository.openPositions();
        int closed = 0;
        int skipped = 0;
        double pnlSum = 0d;
        List<String> skippedInstIds = new ArrayList<>();
        for (ShadowPositionRow pos : open) {
            Double price = enginePrice(pos.instId());
            if (price == null) {
                skipped++;
                skippedInstIds.add(pos.instId());
                continue;
            }
            if (shadowEngine.forceClose(pos, paramsOf(pos.strategyId()), CloseReasons.MANUAL_CLOSE, price)) {
                closed++;
                pnlSum += pos.unrealizedPnl() == null ? 0d : pos.unrealizedPnl();
            } else {
                skipped++;
                skippedInstIds.add(pos.instId());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", open.size());
        out.put("closed", closed);
        out.put("skipped", skipped);
        out.put("skippedInstIds", skippedInstIds);
        out.put("realizedPnlUsd", round2(pnlSum));
        out.put("openPositions", repository.countOpenPositions());
        if (!open.isEmpty()) {
            // tick 每 5s 一轮，清空后策略 universe 里的币会被重新开仓；要彻底停手先把 okx.strategy.enabled 关掉
            // 或把策略 status 移出 CANDIDATE/PROMOTED。
            out.put("notice", "已按最新价逐笔平仓；影子 tick 仍在运行，下一轮可能重新开仓");
        }
        return out;
    }

    /**
     * 重建账本：停掉还会继续开仓的策略 → 清空影子行情账本 → 清空回测与寻优历史 → 重设排期基准。
     *
     * <p>这是「清空当前影子订单和历史记录，再重新跑一批全量回测」的一次性入口，顺序是刻意定的：</p>
     * <ol>
     *   <li><b>先停策略</b>：影子 tick 每 5s 一轮，先清账本再停策略会被下一轮立刻补满，
     *       清完看上去还是「脏」的；</li>
     *   <li><b>再清影子账本</b>：订单/持仓/体检/组合快照整批清（{@code LIVE_ORDER} 真实下单流水除外，
     *       它同时是日额度统计口径）；</li>
     *   <li><b>再清历史</b>：回测批次（结果/成交/资金曲线级联）与寻优执行记录，
     *       否则「这批」无法和旧批区分，页码与排名也会串；</li>
     *   <li><b>最后重设排期基准</b>：清掉执行记录后到期时刻会退回明天，补一条基准记录让排期接着生效。</li>
     * </ol>
     *
     * <p>被停掉的策略默认不恢复：它们的 params/universe 还在库里，需要时把状态改回 CANDIDATE
     * （或重新提升一批新候选），历史与新账本才干净。</p>
     */
    public Map<String, Object> resetLedger(boolean keepScheduleBase) {
        List<Long> runningIds = strategyRepository.runningIds();
        int stopped = strategyRepository.stopIds(runningIds);

        Map<String, Long> cleared = repository.clearLedger();
        int deletedBacktestRuns = backtestRepository.deleteFinishedRuns();
        int deletedAutopilotRuns = autopilotRepository.deleteFinishedRuns();
        Long scheduleBaseRunId = null;
        if (keepScheduleBase) {
            autopilotRepository.insertRun("MANUAL");
            AutopilotRunRow latest = autopilotRepository.lastRun();
            if (latest != null) {
                autopilotRepository.finishRun(latest.id(), "DONE", 0, 0, "{\"scheduleBase\":true}",
                        "schedule-base：账本重建后重设排期基准", null);
                scheduleBaseRunId = latest.id();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stoppedStrategies", stopped);
        out.put("stoppedStrategyIds", runningIds);
        out.put("cleared", cleared);
        out.put("deletedBacktestRuns", deletedBacktestRuns);
        out.put("deletedAutopilotRuns", deletedAutopilotRuns);
        out.put("scheduleBaseRunId", scheduleBaseRunId);
        out.put("ledger", repository.ledgerCounts());
        out.put("notice", "影子行情账本与历史记录已清空，策略已停手；"
                + "真实下单流水（LIVE_ORDER）保留用于日额度与审计。");
        return out;
    }

    /** 按策略取参数；手工持仓（strategy_id 为空）或策略行缺失时用默认参数。 */
    private StrategyParams paramsOf(Long strategyId) {
        if (strategyId == null) {
            return shadowEngine.defaultParams();
        }
        try {
            return strategyRepository.find(strategyId)
                    .map(StrategyRow::paramsJson)
                    .filter(json -> json != null && !json.isBlank())
                    .map(shadowEngine::paramsFromJson)
                    .orElseGet(shadowEngine::defaultParams);
        } catch (RuntimeException ex) {
            return shadowEngine.defaultParams();
        }
    }

    /** 影子订单的平仓原因常量集中在这里，避免各处拼字符串。 */
    static final class CloseReasons {
        static final String MANUAL_CLOSE = "MANUAL_CLOSE";

        private CloseReasons() {
        }
    }

    // ---------------------------------------------------------------- 复制开仓

    /**
     * 复制开仓预检：读最小下单量快照 + 最新价，给出建议张数与建议保证金（只读，不写库）。
     *
     * <p>minOrder 缺失或不可交易时返回 tradable=false、minSz=null 与 notice，前端据此提示先刷新。</p>
     */
    public Map<String, Object> openPreflight(String instId) {
        String id = instId == null ? "" : instId.trim();
        if (id.isEmpty()) {
            throw new BadRequestException("instId is required");
        }
        MinOrderRow minOrder = repository.findMinOrder(id);
        boolean tradable = ShadowEngine.usable(minOrder);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instId", id);
        out.put("tradable", tradable);
        out.put("minSz", tradable ? minOrder.minSz() : null);
        out.put("lotSz", minOrder == null ? null : minOrder.lotSz());
        out.put("notionalPerContractUsd", minOrder == null ? null : minOrder.notionalPerContractUsd());
        out.put("minNotionalUsd", minNotional(minOrder));
        out.put("lastPx", enginePrice(id));
        out.put("suggestedSz", tradable ? minOrder.minSz() : null);
        out.put("suggestedMarginUsd", tradable
                ? minOrder.notionalPerContractUsd() * minOrder.minSz() / ShadowEngine.DEFAULT_LEVERAGE
                : null);
        out.put("leverageMax", ShadowEngine.LEVERAGE_MAX);
        if (!tradable) {
            out.put("notice", "该合约还没有可用的最小下单量快照，请先刷新最小下单量"
                    + "（POST /api/v1/strategy/min-order/refresh）");
        }
        return out;
    }

    /**
     * 复制开仓：校验参数 → 取策略参数/交易默认 → 取价 → 由引擎写 FILLED 影子订单（COPY_OPEN）与 OPEN 持仓。
     *
     * <p>整个过程只写本地影子账本，<b>不会向 OKX 发任何订单</b>。</p>
     */
    public Map<String, Object> open(ShadowOpenRequest request) {
        if (request == null) {
            throw new BadRequestException("request body is required");
        }
        String instId = request.instId() == null ? "" : request.instId().trim();
        if (instId.isEmpty()) {
            throw new BadRequestException("instId is required");
        }
        String side = request.side() == null ? "" : request.side().trim().toLowerCase(Locale.ROOT);
        if (!StrategyParams.LONG.equals(side) && !StrategyParams.SHORT.equals(side)) {
            throw new BadRequestException("side must be long or short");
        }
        if (request.sz() != null && !(request.sz() > 0d)) {
            throw new BadRequestException("sz must be > 0");
        }
        if (request.px() != null && !(request.px() > 0d)) {
            throw new BadRequestException("px must be > 0");
        }
        StrategyParams base = baseParams(request.strategyId());
        int leverage = request.leverage() != null
                ? request.leverage()
                : (request.params() != null && request.params().leverage() != null
                        ? request.params().leverage()
                        : base.leverage());
        checkLeverage(leverage);
        StrategyParams params = mergeParams(base, request, side, leverage);
        Double px = request.px() != null ? request.px() : enginePrice(instId);
        if (px == null) {
            throw new BadRequestException("no mark price for " + instId
                    + "; run POST /api/v1/strategy/shadow/tick first or pass px");
        }
        ShadowEngine.ManualOpenResult result = shadowEngine.openManual(new ShadowEngine.ManualOpenSpec(instId,
                StrategyParams.LONG.equals(side), request.sz(), px, params.leverage(), request.strategyId(), params));
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("id", result.positionId());
        position.put("strategyId", request.strategyId());
        position.put("instId", result.instId());
        position.put("side", result.side());
        position.put("sz", result.sz());
        position.put("entryPx", result.entryPx());
        position.put("markPx", px);
        position.put("notionalUsd", result.notionalUsd());
        position.put("unrealizedPnl", 0d);
        position.put("leverage", params.leverage());
        position.put("liqPx", result.liqPx());
        position.put("marginUsd", result.marginUsd());
        position.put("status", "OPEN");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("position", position);
        out.put("orderId", result.orderId());
        out.put("usedMinSz", result.usedMinSz());
        out.put("sz", result.sz());
        return out;
    }

    private void checkLeverage(int leverage) {
        if (leverage < 1 || leverage > ShadowEngine.LEVERAGE_MAX) {
            throw new BadRequestException("leverage must be within 1.." + ShadowEngine.LEVERAGE_MAX);
        }
    }

    /** strategyId 非空时必须存在，其 params JSON 作为缺省参数；为空则用 Trading 默认参数。 */
    private StrategyParams baseParams(Long strategyId) {
        if (strategyId == null) {
            return shadowEngine.defaultParams();
        }
        StrategyRow row = strategyRepository.find(strategyId)
                .orElseThrow(() -> new BadRequestException("strategy not found: " + strategyId));
        try {
            return shadowEngine.paramsFromJson(row.paramsJson());
        } catch (RuntimeException ex) {
            throw new BadRequestException("strategy " + strategyId + " params invalid: " + ex.getMessage());
        }
    }

    /** 用请求里的 params 覆盖策略参数（未给的字段沿用 base），方向与杠杆由外层显式给出。 */
    private StrategyParams mergeParams(StrategyParams base, ShadowOpenRequest request, String side, int leverage) {
        ShadowOpenRequest.Params p = request.params() == null ? ShadowOpenRequest.Params.empty() : request.params();
        try {
            return new StrategyParams(side,
                    pickDouble(p.initialMarginUsd(), base.initialMarginUsd()),
                    leverage,
                    pickInt(p.maxLayers(), base.maxLayers()),
                    pickDouble(p.layerStepPct(), base.layerStepPct()),
                    pickDouble(p.layerScale(), base.layerScale()),
                    pickDouble(p.takeProfitPct(), base.takeProfitPct()),
                    pickDouble(p.stopLossPct(), base.stopLossPct()),
                    pickInt(p.maxHoldHours(), base.maxHoldHours()),
                    pickDouble(p.feeTaker(), base.feeTaker()),
                    pickDouble(p.feeMaker(), base.feeMaker()),
                    pickDouble(p.fundingPer8hPct(), base.fundingPer8hPct()),
                    pickDouble(p.slippageBps(), base.slippageBps()),
                    base.accountCapitalUsd());
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("invalid params: " + ex.getMessage());
        }
    }

    private static double pickDouble(Double value, double fallback) {
        return value == null ? fallback : value;
    }

    private static int pickInt(Integer value, int fallback) {
        return value == null ? fallback : value;
    }

    private static Double minNotional(MinOrderRow minOrder) {
        if (minOrder == null) {
            return null;
        }
        if (minOrder.minNotionalUsd() != null) {
            return minOrder.minNotionalUsd();
        }
        if (minOrder.notionalPerContractUsd() != null && minOrder.minSz() != null) {
            return minOrder.notionalPerContractUsd() * minOrder.minSz();
        }
        return null;
    }

    /** 最新价：先用上一轮 tick 缓存的行情，再回退到 /tickers 现查。 */
    private Double enginePrice(String instId) {
        Double price = shadowEngine.lastPrice(instId);
        if (price == null || price <= 0d) {
            price = fetchPrice(instId);
        }
        return price == null || price <= 0d ? null : price;
    }

    private Double fetchPrice(String instId) {
        for (JsonNode node : client.getTickers("SWAP")) {
            JsonNode id = node.get("instId");
            if (id == null || !instId.equals(id.asString())) {
                continue;
            }
            for (String field : new String[] {"last", "bidPx", "askPx"}) {
                JsonNode v = node.get(field);
                if (v != null && !v.isNull()) {
                    double px = v.asDouble();
                    if (px > 0d) {
                        return px;
                    }
                }
            }
        }
        return null;
    }

    public List<HealthCheckRow> healthChecks(String level, int limit, int offset) {
        return repository.healthChecks(level, limit, offset);
    }

    public List<HealthCheckRow> latestHealth() {
        return repository.latestHealthChecks();
    }

    public HealthCheckEngine.CheckResult runHealthCheck() {
        return healthCheckEngine.check();
    }
}
