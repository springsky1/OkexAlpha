package com.okexalpha.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.domain.HealthCheckRow;
import com.okexalpha.domain.PortfolioSnapshotRow;
import com.okexalpha.domain.ShadowOrderRow;
import com.okexalpha.domain.ShadowPositionRow;
import com.okexalpha.service.strategy.shadow.HealthCheckEngine;
import com.okexalpha.service.strategy.shadow.ShadowEngine;
import com.okexalpha.service.strategy.shadow.ShadowQueryService;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.PageArgs;
import com.okexalpha.web.dto.ShadowOpenRequest;

/**
 * 影子订单 / 健康度接口（阶段 C / P2、P3，纯本地账本，不发真实订单）。
 *
 * <ul>
 *   <li>GET  /api/v1/strategy/shadow/status                     引擎心跳与最新组合/体检</li>
 *   <li>GET  /api/v1/strategy/shadow/positions?status=OPEN      影子持仓</li>
 *   <li>GET  /api/v1/strategy/shadow/orders?instId=             影子订单</li>
 *   <li>GET  /api/v1/strategy/shadow/portfolio                  组合快照</li>
 *   <li>POST /api/v1/strategy/shadow/tick                       手动跑一轮影子引擎</li>
 *   <li>GET  /api/v1/strategy/shadow/open-preflight?instId=     复制开仓预检（最小张数/最新价/建议值）</li>
 *   <li>POST /api/v1/strategy/shadow/open                       复制一笔真实订单进影子账本（不发单）</li>
 *   <li>POST /api/v1/strategy/shadow/positions/{id}/close       手动平掉一个影子持仓</li>
 *   <li>POST /api/v1/strategy/shadow/positions/close-all         一键清空影子账本（逐笔按最新价平仓）</li>
 *   <li>POST /api/v1/strategy/shadow/ledger/reset                重建账本（停策略 + 清影子账本/回测/寻优历史）</li>
 *   <li>GET  /api/v1/strategy/health/latest                     最近一轮体检结论</li>
 *   <li>GET  /api/v1/strategy/health/checks?level=FAIL          体检历史</li>
 *   <li>POST /api/v1/strategy/health/check                      手动跑一轮体检</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy")
public class StrategyShadowController {

    private final ShadowQueryService service;

    public StrategyShadowController(ShadowQueryService service) {
        this.service = service;
    }

    @GetMapping("/shadow/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(service.status());
    }

    /** 复制开仓预检：最小下单量快照 + 最新价 + 建议张数/保证金。 */
    @GetMapping("/shadow/open-preflight")
    public ApiResponse<Map<String, Object>> openPreflight(@RequestParam(required = false) String instId) {
        return ApiResponse.ok(service.openPreflight(instId));
    }

    /** 复制开仓：只写本地影子账本，不会向 OKX 发单。 */
    @PostMapping("/shadow/open")
    public ApiResponse<Map<String, Object>> open(@RequestBody ShadowOpenRequest body) {
        return ApiResponse.ok(service.open(body));
    }

    @GetMapping("/shadow/positions")
    public ApiResponse<List<ShadowPositionRow>> positions(@RequestParam(required = false) String status,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 100, 500);
        return ApiResponse.ok(service.positions(status, page.limit(), page.offset()));
    }

    @GetMapping("/shadow/orders")
    public ApiResponse<List<ShadowOrderRow>> orders(@RequestParam(required = false) String status,
            @RequestParam(required = false) String instId, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 100, 500);
        return ApiResponse.ok(service.orders(status, instId, page.limit(), page.offset()));
    }

    /** 单账户账本总览（权益/可用资金/保证金/费用/引擎状态）。 */
    @GetMapping("/shadow/overview")
    public ApiResponse<Map<String, Object>> overview() {
        return ApiResponse.ok(service.overview());
    }

    /** 交易记录（持仓回合，含已平仓与未平仓），服务端筛选与分页。 */
    @GetMapping("/shadow/trades")
    public ApiResponse<Map<String, Object>> trades(@RequestParam(required = false) String status,
            @RequestParam(required = false) String instId, @RequestParam(required = false) String side,
            @RequestParam(required = false) String ownerKey, @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 50, 200);
        return ApiResponse.ok(service.trades(status, instId, side, ownerKey, keyword, page.limit(), page.offset()));
    }

    /** 订单/成交明细（排除真实下单审计 LIVE_AUDIT）。 */
    @GetMapping("/shadow/executions")
    public ApiResponse<Map<String, Object>> executions(@RequestParam(required = false) String status,
            @RequestParam(required = false) String instId, @RequestParam(required = false) String action,
            @RequestParam(required = false) String keyword, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 100, 500);
        return ApiResponse.ok(service.executions(status, instId, action, keyword, page.limit(), page.offset()));
    }

    @GetMapping("/shadow/cash-ledger")
    public ApiResponse<Map<String, Object>> cashLedger(@RequestParam(required = false) String entryType,
            @RequestParam(required = false) Long tradeId, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 100, 500);
        return ApiResponse.ok(service.cashLedger(entryType, tradeId, page.limit(), page.offset()));
    }

    @GetMapping("/shadow/equity-curve")
    public ApiResponse<Map<String, Object>> equityCurve(@RequestParam(required = false) String range,
            @RequestParam(required = false) Integer maxPoints, @RequestParam(required = false) Long fromMs,
            @RequestParam(required = false) Long toMs) {
        return ApiResponse.ok(service.equityCurve(range, maxPoints, fromMs, toMs));
    }

    /** 恢复被手动平仓冷却阻止的自动再开仓（不传 instId 表示恢复全部）。 */
    @PostMapping("/shadow/reentry/resume")
    public ApiResponse<Map<String, Object>> resumeReentry(@RequestParam(required = false) String instId) {
        return ApiResponse.ok(service.resumeReentry(instId));
    }

    @GetMapping("/shadow/portfolio")
    public ApiResponse<List<PortfolioSnapshotRow>> portfolio(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 200, 1000);
        return ApiResponse.ok(service.portfolio(page.limit(), page.offset()));
    }

    @PostMapping("/shadow/tick")
    public ApiResponse<Map<String, Object>> tick() {
        ShadowEngine.TickResult result = service.tick();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("strategies", result.strategies());
        body.put("opened", result.opened());
        body.put("closed", result.closed());
        body.put("layered", result.layered());
        body.put("marked", result.marked());
        body.put("skipped", result.skipped());
        body.put("durationMs", result.durationMs());
        body.put("note", result.note());
        return ApiResponse.ok(body);
    }

    @PostMapping("/shadow/positions/{id}/close")
    public ApiResponse<Map<String, Object>> closePosition(@PathVariable long id) {
        return ApiResponse.ok(service.closePosition(id));
    }

    /** 一键清空影子账本：逐笔按最新价平仓（含手续费/资金费/订单流水），用于复盘重建。 */
    @PostMapping("/shadow/positions/close-all")
    public ApiResponse<Map<String, Object>> closeAllPositions() {
        return ApiResponse.ok(service.closeAllPositions());
    }

    /**
     * 重建账本：停策略 → 清影子行情账本 → 清回测与寻优历史 → 重设排期基准。
     *
     * <p>{@code keepScheduleBase=false} 时不写排期基准记录（比如只想清数据、不关心下次到期时刻）；默认写，
     * 这样清完历史再提一批新回测时，自动寻优的排期不会因为基准消失而跳到明天。</p>
     */
    @PostMapping("/shadow/ledger/reset")
    public ApiResponse<Map<String, Object>> resetLedger(
            @RequestParam(defaultValue = "true") boolean keepScheduleBase) {
        return ApiResponse.ok(service.resetLedger(keepScheduleBase));
    }

    @GetMapping("/health/latest")
    public ApiResponse<List<HealthCheckRow>> latestHealth() {
        return ApiResponse.ok(service.latestHealth());
    }

    @GetMapping("/health/checks")
    public ApiResponse<List<HealthCheckRow>> healthChecks(@RequestParam(required = false) String level,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 100, 500);
        return ApiResponse.ok(service.healthChecks(level, page.limit(), page.offset()));
    }

    @PostMapping("/health/check")
    public ApiResponse<Map<String, Object>> runHealthCheck() {
        HealthCheckEngine.CheckResult result = service.runHealthCheck();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", result.ok());
        body.put("warn", result.warn());
        body.put("fail", result.fail());
        body.put("autoExited", result.autoExited());
        body.put("durationMs", result.durationMs());
        body.put("summary", result.summary());
        return ApiResponse.ok(body);
    }
}
