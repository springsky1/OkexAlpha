package com.okexalpha.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.domain.EntrySignalRow;
import com.okexalpha.domain.ScreenRow;
import com.okexalpha.domain.ScreenSnapshotRow;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.service.strategy.screener.EntrySignalService;
import com.okexalpha.service.strategy.screener.ScreenerService;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.PageArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 选币筛选（screener）的查询 / 手动跑一轮 / 信号采纳接口。
 *
 * <ul>
 *   <li>GET  /api/v1/strategy/screener/latest    最近一轮快照 + 通过者明细</li>
 *   <li>GET  /api/v1/strategy/screener/rows      指定快照的明细（passedOnly 只看通过者）</li>
 *   <li>POST /api/v1/strategy/screener/run       立刻跑一轮（不受 enabled 开关限制）</li>
 *   <li>GET  /api/v1/strategy/screener/signals   待采纳 / 历史信号</li>
 *   <li>POST /api/v1/strategy/screener/signals/{id}/take 采纳信号，按最低可开张数开一笔影子单</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/screener")
public class StrategyScreenerController {

    private final ScreenerService screenerService;
    private final EntrySignalService entrySignalService;
    private final ObjectMapper objectMapper;

    public StrategyScreenerController(ScreenerService screenerService, EntrySignalService entrySignalService,
                                      ObjectMapper objectMapper) {
        this.screenerService = screenerService;
        this.entrySignalService = entrySignalService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/latest")
    public ApiResponse<Map<String, Object>> latest(@RequestParam(required = false) Integer limit,
                                                   @RequestParam(required = false) Boolean passedOnly) {
        int size = PageArgs.of(limit, 0, 100, 500).limit();
        boolean only = passedOnly == null || passedOnly;
        return screenerService.latestSnapshot()
                .map(snapshot -> ApiResponse.ok(body(snapshot,
                        screenerService.rows(snapshot.id(), only, size))))
                .orElseGet(() -> ApiResponse.ok(emptyBody()));
    }

    @GetMapping("/rows")
    public ApiResponse<Map<String, Object>> rows(@RequestParam long snapshotId,
                                                 @RequestParam(required = false) Integer limit,
                                                 @RequestParam(required = false) Boolean passedOnly) {
        int size = PageArgs.of(limit, 0, 200, 1000).limit();
        boolean only = passedOnly == null || passedOnly;
        return ApiResponse.ok(body(null, screenerService.rows(snapshotId, only, size)));
    }

    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run() {
        ScreenerService.RunResult result = screenerService.runOnce("manual");
        Map<String, Object> out = body(result.snapshot(), result.rows());
        out.put("signals", result.signals().stream().map(StrategyScreenerController::signalView).toList());
        out.put("elapsedMs", result.elapsedMs());
        return ApiResponse.ok(out);
    }

    @GetMapping("/signals")
    public ApiResponse<Map<String, Object>> signals(@RequestParam(required = false) String status,
                                                    @RequestParam(required = false) Integer limit) {
        int size = PageArgs.of(limit, 0, 100, 500).limit();
        List<EntrySignalRow> rows = entrySignalService.recent(status, size);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signals", rows.stream().map(StrategyScreenerController::signalView).toList());
        out.put("count", rows.size());
        return ApiResponse.ok(out);
    }

    @PostMapping("/signals/{id}/take")
    public ApiResponse<Map<String, Object>> take(@PathVariable long id) {
        EntrySignalService.TakeResult result = entrySignalService.take(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("signal", signalView(result.signal()));
        out.put("position", result.position());
        out.put("gate", result.gate());
        return ApiResponse.ok(out);
    }

    private Map<String, Object> body(ScreenSnapshotRow snapshot, List<ScreenRow> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        /* snapshot 键始终存在（/rows 传 null 时也占位），前端不用区分两种响应形状 */
        out.put("snapshot", null);
        if (snapshot != null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("id", snapshot.id());
            meta.put("runId", snapshot.runId());
            meta.put("createdAtMs", snapshot.createdAtMs());
            meta.put("universeSize", snapshot.universeSize());
            meta.put("passedCount", snapshot.passedCount());
            meta.put("rejectedCount", snapshot.rejectedCount());
            meta.put("weights", tree(snapshot.weightsJson()));
            meta.put("params", tree(snapshot.paramsJson()));
            out.put("snapshot", meta);
        }
        List<Map<String, Object>> view = new ArrayList<>();
        for (ScreenRow row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("instId", row.instId());
            item.put("score", row.score());
            item.put("rank", row.rank());
            item.put("passed", row.passed());
            item.put("rejectCode", row.rejectCode());
            item.put("components", tree(row.componentsJson()));
            view.add(item);
        }
        out.put("rows", view);
        out.put("count", view.size());
        return out;
    }

    private static Map<String, Object> emptyBody() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", null);
        out.put("rows", List.of());
        out.put("count", 0);
        out.put("notice", "还没有筛过：POST /api/v1/strategy/screener/run 先跑一轮");
        return out;
    }

    private static Map<String, Object> signalView(EntrySignalRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("snapshotId", row.snapshotId());
        out.put("instId", row.instId());
        out.put("side", row.side());
        out.put("rule", row.rule());
        out.put("score", row.score());
        out.put("rank", row.rank());
        out.put("priceAtSignal", row.priceAtSignal());
        out.put("signalTsMs", row.signalTsMs());
        out.put("ttlMs", row.ttlMs());
        out.put("status", row.status());
        out.put("rejectReason", row.rejectReason());
        out.put("shadowPositionId", row.shadowPositionId());
        return out;
    }

    private JsonNode tree(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (RuntimeException e) {
            return null;
        }
    }
}