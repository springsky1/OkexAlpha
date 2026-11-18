package com.okexalpha.web;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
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
        AutopilotService.ConfigUpdate update = new AutopilotService.ConfigUpdate(request.enabled(),
                request.intervalDays(), request.runAt(), request.bar(), request.coinLimit(), request.combos(),
                request.autoPromote(), request.autoShadow(), request.autoReal(), request.maxRealOrders(),
                request.actor());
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
}
