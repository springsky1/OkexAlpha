package com.okexalpha.web;

import com.okexalpha.service.strategy.StrategyBacktestV2Service;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.StrategyBacktestV2Request;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HTTP facade for the V2 strategy backtest workbench. */
@RestController
@RequestMapping("/api/v1/strategy/backtest-v2")
public class StrategyBacktestV2Controller {
    private final StrategyBacktestV2Service service;

    public StrategyBacktestV2Controller(StrategyBacktestV2Service service) {
        this.service = service;
    }

    @GetMapping("/presets")
    public ApiResponse<Map<String, Object>> presets() {
        return ApiResponse.ok(service.presets());
    }

    @PostMapping("/preview")
    public ApiResponse<Map<String, Object>> preview(@RequestBody StrategyBacktestV2Request request) {
        return ApiResponse.ok(service.preview(request));
    }

    @PostMapping("/runs")
    public ApiResponse<Map<String, Object>> submit(@RequestBody StrategyBacktestV2Request request) {
        return ApiResponse.ok(service.submit(request));
    }

    @GetMapping("/runs")
    public ApiResponse<Map<String, Object>> runs(@RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return ApiResponse.ok(service.runs(limit, offset));
    }

    @GetMapping("/runs/{runId}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long runId) {
        return ApiResponse.ok(service.detail(runId));
    }

    @GetMapping("/reconciliation")
    public ApiResponse<Map<String, Object>> reconciliation(@RequestParam(required = false) Long runId,
            @RequestParam(required = false) String instId,
            @RequestParam(required = false) String algoId) {
        return ApiResponse.ok(service.reconciliationSummary(runId, instId, algoId));
    }
}
