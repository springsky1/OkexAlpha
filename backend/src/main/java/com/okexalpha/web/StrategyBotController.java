package com.okexalpha.web;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.service.strategy.bot.MartingaleBotService;
import com.okexalpha.service.strategy.health.DcaBotService;
import com.okexalpha.web.dto.ApiResponse;

import tools.jackson.databind.JsonNode;

/**
 * 官方合约马丁机器人（tradingBot/dca，algoOrdType=contract_dca）的运维面。
 *
 * <p>先 {@code GET /bot/preview} 核对参数与首单金额，确认后才 {@code POST /bot/create}；
 * 创建成功用 {@code GET /bot/ongoing} 看官方账本，{@code POST /bot/stop} 收工。</p>
 *
 * <p>{@code POST /bot/create} 走的是 {@link DcaBotService} 而不是裸的 MartingaleBotService：
 * 前者会在拿到 algoId 后立刻把参数快照登记进本地账本，健康度才有得比。
 * 只读接口仍直接透传 MartingaleBotService，不需要本地记账。</p>
 */
@RestController
@RequestMapping("/api/v1/strategy/bot")
public class StrategyBotController {

    private final MartingaleBotService botService;
    private final DcaBotService dcaBotService;

    public StrategyBotController(MartingaleBotService botService, DcaBotService dcaBotService) {
        this.botService = botService;
        this.dcaBotService = dcaBotService;
    }

    /**
     * 进行中的官方马丁机器人。
     *
     * <p>不传 algoOrdType 时默认查 contract_dca —— 官方该接口把 algoOrdType 当必填，
     * 漏传会返回 50014 "Parameter algoOrdType can not be empty."。</p>
     */
    @GetMapping("/ongoing")
    public ApiResponse<List<JsonNode>> ongoing(@RequestParam(required = false) String algoOrdType) {
        return ApiResponse.ok(botService.ongoing(algoOrdType));
    }

    /** 历史马丁机器人。 */
    @GetMapping("/history")
    public ApiResponse<List<JsonNode>> history(@RequestParam(required = false) String algoOrdType,
            @RequestParam(required = false) String algoId,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(botService.history(algoOrdType, algoId, limit));
    }

    /** 某机器人的持仓与浮盈。 */
    @GetMapping("/positions")
    public ApiResponse<List<JsonNode>> positions(@RequestParam String algoId) {
        return ApiResponse.ok(botService.positions(algoId));
    }

    /** 某机器人的子订单（加仓 / 止盈成交明细）。 */
    @GetMapping("/sub-orders")
    public ApiResponse<List<JsonNode>> subOrders(@RequestParam String algoId) {
        return ApiResponse.ok(botService.subOrders(algoId));
    }

    /** 预演：只算请求体，不发单、不动钱。 */
    @GetMapping("/preview")
    public ApiResponse<Map<String, Object>> preview(@RequestParam String instId,
            @RequestParam(required = false) Long strategyId,
            @RequestParam(required = false) Double initOrdAmt) {
        return ApiResponse.ok(botService.preview(instId, strategyId, initOrdAmt));
    }

    /**
     * 方向确认闸预检：返回该币最近 72h 1H 走势是否还允许顺向开仓（只读，不下单）。
     *
     * <p>批量开单前先过一遍它，避免「回测选出来的币在真实时点已经走完行情」。</p>
     */
    @GetMapping("/gate")
    public ApiResponse<Object> gate(@RequestParam String instId,
            @RequestParam(required = false) Long strategyId) {
        return ApiResponse.ok(botService.directionGate(instId, strategyId));
    }

    /** 创建官方合约马丁机器人（真实下单，占用保证金），并登记进本地账本。 */
    @PostMapping("/create")
    public ApiResponse<Map<String, Object>> create(@RequestParam String instId,
            @RequestParam(required = false) Long strategyId,
            @RequestParam(required = false) Double initOrdAmt) {
        return ApiResponse.ok(dcaBotService.create(instId, strategyId, initOrdAmt));
    }

    /**
     * 原样透传一段 contract_dca 请求体（诊断用）：用于逐个字段排查官方 50014/1 这类模糊报错。
     * 不经过本地参数推导，调用方必须自己给全 algoOrdType/instId 等字段。
     */
    @PostMapping("/create-raw")
    public ApiResponse<List<JsonNode>> createRaw(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(botService.createRaw(body));
    }

    /** 停止官方合约马丁机器人。 */
    @PostMapping("/stop")
    public ApiResponse<Map<String, Object>> stop(@RequestParam String algoId,
            @RequestParam String instId) {
        return ApiResponse.ok(botService.stop(algoId, instId));
    }

    // ------------------------------------------------------------------ 本地账本

    /** 本地仍认为是活的机器人（含参数快照与发现来源），健康度「按机器人」页的数据源。 */
    @GetMapping("/ledger")
    public ApiResponse<List<DcaBotRow>> ledger(@RequestParam(required = false) String instId) {
        return ApiResponse.ok(instId == null || instId.isBlank()
                ? dcaBotService.liveBots()
                : dcaBotService.liveBots(instId));
    }

    /** 某合约的机器人历史（含已关账）。 */
    @GetMapping("/ledger/history")
    public ApiResponse<List<DcaBotRow>> ledgerHistory(@RequestParam String instId,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(dcaBotService.history(instId, limit));
    }

    /** 手工触发一轮对账（诊断用；定时任务默认每 5 分钟一次）。 */
    @PostMapping("/reconcile")
    public ApiResponse<DcaBotService.ReconcileResult> reconcile() {
        return ApiResponse.ok(dcaBotService.reconcile());
    }
}