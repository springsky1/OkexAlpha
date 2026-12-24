package com.okexalpha.web;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.strategy.autopilot.AutopilotService;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.AutopilotConfigRequest;
import com.okexalpha.web.dto.PageArgs;

/**
 * 自动寻优接口（策略回测页的开关卡片）。
 *
 * <ul>
 *   <li>GET  /api/v1/strategy/autopilot        配置 + 下次到期 + 最近一次执行 + 交易模式快照</li>
 *   <li>POST /api/v1/strategy/autopilot/config 更新配置（部分字段，落库，重启保持）</li>
 *   <li>POST /api/v1/strategy/autopilot/run    立即运行一次（202，返回 autopilotRunId）</li>
 *   <li>GET  /api/v1/strategy/autopilot/runs   执行记录（分页）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/autopilot")
public class StrategyAutopilotController {

    private final AutopilotService service;

    public StrategyAutopilotController(AutopilotService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(service.status());
    }

    @PostMapping("/config")
    public ApiResponse<Map<String, Object>> updateConfig(@RequestBody AutopilotConfigRequest request) {
        // 开单类型是页面的唯一真源：给了 orderType 就换算成两个开关，覆盖同时带来的 autoShadow / autoReal
        Boolean autoShadow = request.autoShadow();
        Boolean autoReal = request.autoReal();
        if (request.orderType() != null && !request.orderType().isBlank()) {
            boolean[] flags = AutopilotService.orderTypeFlags(request.orderType());
            autoShadow = flags[0];
            autoReal = flags[1];
        }
        AutopilotService.ConfigUpdate update = new AutopilotService.ConfigUpdate(request.enabled(),
                request.intervalDays(), request.runAt(), request.bar(), request.coinLimit(), request.combos(),
                request.autoPromote(), autoShadow, autoReal, request.maxRealOrders(), request.preset(),
                request.actor(), request.paramRanges());
        return ApiResponse.ok(service.updateConfig(update));
    }

    @PostMapping("/run")
    public ResponseEntity<ApiResponse<Map<String, Object>>> run() {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(service.runNow()));
    }

    @GetMapping("/runs")
    public ApiResponse<Map<String, Object>> runs(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 20, 200);
        return ApiResponse.ok(service.runs(page.limit(), page.offset()));
    }

    /** 单条寻优记录的结构化明细（含各预设回测批次与判定）。 */
    @GetMapping("/runs/{id}")
    public ApiResponse<Map<String, Object>> runDetail(@PathVariable long id) {
        return ApiResponse.ok(service.detail(id));
    }
}
