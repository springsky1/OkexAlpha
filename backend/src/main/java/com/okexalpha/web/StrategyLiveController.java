package com.okexalpha.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.strategy.live.GateReport;
import com.okexalpha.service.strategy.live.LiveTradingService;
import com.okexalpha.service.strategy.live.TradingGate;
import com.okexalpha.service.strategy.live.TradingModeService;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.LiveLeverageRequest;
import com.okexalpha.web.dto.LiveOrderRequest;
import com.okexalpha.web.dto.TradingModeRequest;

/**
 * 实盘门禁与受控下单接口（阶段 C / P4）。
 *
 * <ul>
 *   <li>GET  /api/v1/strategy/live/gate     门禁检查明细（默认 mode=SHADOW 时 liveAllowed=false）</li>
 *   <li>GET  /api/v1/strategy/live/account  交易所账户余额/持仓（未配密钥时 configured=false）</li>
 *   <li>POST /api/v1/strategy/live/orders   受控下单（门禁不通过返回 422，绝不触网）</li>
 *   <li>GET  /api/v1/strategy/live/mode     交易模式（页面开关）：有效值 / yml 默认 / 页面覆盖值</li>
 *   <li>POST /api/v1/strategy/live/mode     切换交易模式（持久化，重启保持；REAL 需确认口令）</li>
 *   <li>POST /api/v1/strategy/live/mode/reset 恢复 yml 默认模式</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/live")
public class StrategyLiveController {

    private final LiveTradingService service;
    private final TradingModeService modeService;

    public StrategyLiveController(LiveTradingService service, TradingModeService modeService) {
        this.service = service;
        this.modeService = modeService;
    }

    @GetMapping("/gate")
    public ApiResponse<Map<String, Object>> gate() {
        GateReport report = service.report();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", report.mode());
        body.put("liveAllowed", report.liveAllowed());
        body.put("blockers", report.blockers());
        body.put("checks", report.checks());
        body.put("caps", report.caps());
        return ApiResponse.ok(body);
    }

    @GetMapping("/account")
    public ApiResponse<Map<String, Object>> account() {
        return ApiResponse.ok(service.account());
    }

    @PostMapping("/orders")
    public ApiResponse<Map<String, Object>> placeOrder(@RequestBody LiveOrderRequest request) {
        return ApiResponse.ok(service.placeOrder(request));
    }

    /** 把单个合约的杠杆设回回测值（门禁与 REAL 确认口令同下单）。 */
    /** 交易模式状态：effective 是真正生效的值（页面覆盖 > yml 默认）。 */
    @GetMapping("/mode")
    public ApiResponse<Map<String, Object>> mode() {
        return ApiResponse.ok(modeService.status());
    }

    /** 切换交易模式；REAL 必须带 confirm=CONFIRM-REAL-TRADING。 */
    @PostMapping("/mode")
    public ApiResponse<Map<String, Object>> switchMode(@RequestBody TradingModeRequest request) {
        return ApiResponse.ok(modeService.switchTo(request.mode(), request.actor(), request.confirm()));
    }

    /** 删除页面覆盖值，回到 yml 默认。 */
    @PostMapping("/mode/reset")
    public ApiResponse<Map<String, Object>> resetMode(@RequestParam(required = false) String actor) {
        return ApiResponse.ok(modeService.reset(actor));
    }

    @PostMapping("/leverage")
    public ApiResponse<Map<String, Object>> setLeverage(@RequestBody LiveLeverageRequest request) {
        return ApiResponse.ok(service.setLeverage(request));
    }
}
