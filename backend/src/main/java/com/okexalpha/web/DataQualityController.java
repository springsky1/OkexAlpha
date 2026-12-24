package com.okexalpha.web;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.backfill.KlineGapMonitorService;
import com.okexalpha.service.strategy.DataQualityService;
import com.okexalpha.web.dto.ApiResponse;

/**
 * 数据缺陷体检接口（阶段 C / P5）。
 *
 * <p>{@code GET /api/v1/data/quality?bar=1m&gapLimit=20} 返回该周期下每个合约的覆盖率、
 * 缺口总数与最大的若干缺口，用于判断"一年数据够不够用、哪几段缺"。</p>
 */
@RestController
@RequestMapping("/api/v1/data")
public class DataQualityController {

    private final DataQualityService service;
    private final KlineGapMonitorService gapMonitor;

    public DataQualityController(DataQualityService service, KlineGapMonitorService gapMonitor) {
        this.service = service;
        this.gapMonitor = gapMonitor;
    }

    @GetMapping("/quality")
    public ApiResponse<Map<String, Object>> quality(@RequestParam(required = false) String bar,
            @RequestParam(required = false) Integer gapLimit) {
        return ApiResponse.ok(service.report(bar == null || bar.isBlank() ? "1m" : bar,
                gapLimit == null ? 20 : gapLimit));
    }

    /** 窗口化缺口巡检（即时查询）：只看 live SWAP，默认最近 48h、5m CANDLE、最多 20 条最差缺口。 */
    @GetMapping("/gaps")
    public ApiResponse<KlineGapMonitorService.BarReport> gaps(@RequestParam(required = false) String bar,
            @RequestParam(required = false) String klineType,
            @RequestParam(required = false) Long hours,
            @RequestParam(required = false) Integer limit) {
        long h = hours == null ? 48L : Math.max(1L, Math.min(1488L, hours));
        long now = System.currentTimeMillis();
        return ApiResponse.ok(gapMonitor.scan(bar == null || bar.isBlank() ? "5m" : bar,
                klineType == null || klineType.isBlank() ? "CANDLE" : klineType,
                now - h * 3_600_000L, now, limit == null ? 20 : limit));
    }

    /** 最近一次定时缺口巡检结果（KlineGapMonitorService，每 30 分钟一轮）。 */
    @GetMapping("/gaps/status")
    public ApiResponse<KlineGapMonitorService.ScanStatus> gapsStatus() {
        return ApiResponse.ok(gapMonitor.lastScan());
    }
}
