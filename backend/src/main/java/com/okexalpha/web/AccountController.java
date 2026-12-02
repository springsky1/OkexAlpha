package com.okexalpha.web;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.account.AccountService;
import com.okexalpha.service.account.ExchangeMirrorService;
import com.okexalpha.service.strategy.running.RunningEquitySampler;
import com.okexalpha.service.strategy.running.RunningOrderService;
import com.okexalpha.web.dto.ApiResponse;

/**
 * 账户节点：凭证就绪状态 / 余额 / 持仓 / 我的订单，以及订单中心用的交易所订单本地镜像。
 *
 * <p>除 exchange/sync（只读交易所、写本地镜像）、running/sync（补一个曲线采样点并重取本地快照，<b>不碰交易所</b>）
 * 与 strategy-center/{id}/status（只改本地状态）外全部为 GET；
 * 响应里不出现 secretKey / passphrase 原文，apiKey 已脱敏。</p>
 */
@RestController
@RequestMapping("/api/v1/account")
public class AccountController {

    private final AccountService accountService;
    private final ExchangeMirrorService exchangeMirrorService;
    private final RunningOrderService runningOrderService;
    private final RunningEquitySampler runningEquitySampler;

    public AccountController(AccountService accountService, ExchangeMirrorService exchangeMirrorService,
            RunningOrderService runningOrderService, RunningEquitySampler runningEquitySampler) {
        this.accountService = accountService;
        this.exchangeMirrorService = exchangeMirrorService;
        this.runningOrderService = runningOrderService;
        this.runningEquitySampler = runningEquitySampler;
    }

    /** 凭证 + 交易所账户配置（acctLv / posMode / 权限）。 */
    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary() {
        return ApiResponse.ok(accountService.summary());
    }

    /** 账户余额（多币种明细）。 */
    @GetMapping("/balance")
    public ApiResponse<Map<String, Object>> balance() {
        return ApiResponse.ok(accountService.balance());
    }

    /** 当前持仓（默认 SWAP）。 */
    @GetMapping("/positions")
    public ApiResponse<Map<String, Object>> positions(
            @RequestParam(required = false) String instType) {
        return ApiResponse.ok(accountService.positions(instType));
    }

    /**
     * 我的订单。
     *
     * @param state local（本地影子账本，默认）/ pending（交易所挂单）/ history（交易所历史订单）
     */
    @GetMapping("/orders")
    public ApiResponse<Map<String, Object>> orders(
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(accountService.orders(state, instType, instId, limit));
    }

    /** 历史仓位（已平仓，交易所保留最近 3 个月）。 */
    @GetMapping("/positions-history")
    public ApiResponse<Map<String, Object>> positionsHistory(
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(accountService.positionsHistory(instType, limit));
    }

    /** 成交明细（最近 3 个月）。 */
    @GetMapping("/fills")
    public ApiResponse<Map<String, Object>> fills(
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(accountService.fills(instType, limit));
    }

    /** 资金账单（最近 7 天）。 */
    @GetMapping("/bills")
    public ApiResponse<Map<String, Object>> bills(
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(accountService.bills(limit));
    }

    /** 借币/还币记录。 */
    @GetMapping("/borrow-repay")
    public ApiResponse<Map<String, Object>> borrowRepay(
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String instId) {
        return ApiResponse.ok(accountService.borrowRepay(limit, instId));
    }

    /** 订单中心策略 tab 的本地聚合（累计投入 / 收益 / 仓位数 / 订单数）。 */
    @GetMapping("/strategy-center")
    public ApiResponse<Map<String, Object>> strategyCenter(
            @RequestParam(required = false) String state,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return ApiResponse.ok(accountService.strategyCenter(state, limit, offset));
    }

    /** 停止/启用策略：只改本地状态，不碰交易所。 */
    @PostMapping("/strategy-center/{id}/status")
    public ApiResponse<Map<String, Object>> strategyCenterStatus(
            @PathVariable long id,
            @RequestBody(required = false) StatusRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request body is required");
        }
        return ApiResponse.ok(accountService.setStrategyStatus(id, request.status()));
    }

    /** 订单中心镜像状态（本地有没有同步过、最后同步时间）。 */
    @GetMapping("/exchange/status")
    public ApiResponse<Map<String, Object>> exchangeStatus() {
        return ApiResponse.ok(exchangeMirrorService.status());
    }

    /**
     * 从交易所同步一轮订单镜像：挂单 + 历史委托 + 已平仓仓位 + 逐笔成交。
     *
     * <p>只读交易所，写本地 okx_exchange_* 三张表；失败时返回 error 块，本地已有数据保持不变。</p>
     */
    @PostMapping("/exchange/sync")
    public ApiResponse<Map<String, Object>> exchangeSync(
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false, defaultValue = "false") boolean force) {
        return ApiResponse.ok(exchangeMirrorService.sync(instType, limit, force));
    }

    /** 本地镜像的委托订单（all / pending / history）。 */
    @GetMapping("/exchange/orders")
    public ApiResponse<Map<String, Object>> exchangeOrders(
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return ApiResponse.ok(exchangeMirrorService.orders(state, instType, instId, limit, offset));
    }

    /** 本地镜像的已平仓仓位。 */
    @GetMapping("/exchange/positions")
    public ApiResponse<Map<String, Object>> exchangePositions(
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return ApiResponse.ok(exchangeMirrorService.positions(instType, instId, limit, offset));
    }

    /** 本地镜像的逐笔成交。 */
    @GetMapping("/exchange/fills")
    public ApiResponse<Map<String, Object>> exchangeFills(
            @RequestParam(required = false) String instType,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        return ApiResponse.ok(exchangeMirrorService.fills(instType, instId, limit, offset));
    }

    /**
     * 运行中的订单：交易所实时持仓 + 官方马丁机器人 + 影子策略，三类合成一张卡片列表。
     *
     * @param kind  all（默认）/ perp / martingale / shadow，非法值 → 400 INVALID_PARAM
     * @param limit 条数上限（默认 100，上限 200）
     */
    @GetMapping("/running")
    public ApiResponse<Map<String, Object>> running(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(runningOrderService.running(kind, limit));
    }

    /**
     * 手动同步运行中订单：先补一个曲线采样点，再重取本地快照。
     *
     * <p><b>不访问交易所</b>——运行中的三类数据源本身是实时读数，这里只是把「此刻」写进采样表，
     * 让收益曲线不必等最长 60s 的定时节奏。要刷新交易所镜像请用 exchange/sync。</p>
     *
     * <p>采样失败/空仓不外抛：{@code sampled} 为 0，列表照常返回；另一轮采样正在进行时
     * {@code sampled} 为 -1 并在 notice 里说明，HTTP 仍是 200。</p>
     *
     * @param kind  all（默认）/ perp / martingale / shadow，非法值 → 400 INVALID_PARAM
     * @param limit 条数上限（默认 100，上限 200）
     */
    @PostMapping("/running/sync")
    public ApiResponse<Map<String, Object>> runningSync(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit) {
        RunningEquitySampler.SampleTick tick = runningEquitySampler.sampleNow();
        Map<String, Object> data = runningOrderService.running(kind, limit);
        data.put("sampled", tick.written());
        data.put("sampledAt", tick.tsMs() > 0 ? tick.tsMs() : null);
        data.put("notice", tick.written() < 0 ? "另一次采样正在进行，本次仅重取列表" : null);
        return ApiResponse.ok(data);
    }

    /**
     * 某个运行项的权益曲线（采样表 okx_running_equity，按 tsMs 升序）。
     *
     * @param kind  perp / martingale / shadow（必填）
     * @param key   列表接口返回的 key 原值（必填，缺失 → 400）
     * @param limit 点数上限（默认 500，上限 2000）
     */
    @GetMapping("/running/equity")
    public ApiResponse<Map<String, Object>> runningEquity(
            @RequestParam(required = true) String kind,
            @RequestParam(required = true) String key,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(runningOrderService.equity(kind, key, limit));
    }

    /** POST /strategy-center/{id}/status 的请求体。 */
    public record StatusRequest(String status) {
    }
}
