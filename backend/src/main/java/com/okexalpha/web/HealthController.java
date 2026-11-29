package com.okexalpha.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.strategy.health.HealthQueryService;
import com.okexalpha.service.strategy.health.HealthRunService;
import com.okexalpha.web.dto.ApiResponse;

/**
 * 健康度 V3 接口：按币 / 按机器人 / 组合与系统 / 判定流水 / 规则准确率。
 *
 * <p>路径和旧的 {@code /health/latest}、{@code /health/checks} 并列而不覆盖，
 * 因为旧端点服务于「最近一轮九条老规则」的看板，V3 是另一套对象模型。
 * 等前端切完再决定要不要合并。</p>
 *
 * <ul>
 *   <li>GET  /api/v1/strategy/health/rules            规则元数据（前端不再硬编码规则名）</li>
 *   <li>GET  /api/v1/strategy/health/coins            按币视图</li>
 *   <li>GET  /api/v1/strategy/health/coins/{instId}   单币详情</li>
 *   <li>GET  /api/v1/strategy/health/bots             按机器人视图</li>
 *   <li>GET  /api/v1/strategy/health/bots/{algoId}    单机器人详情</li>
 *   <li>GET  /api/v1/strategy/health/system           组合层 + 系统层</li>
 *   <li>POST /api/v1/strategy/health/pin              人工静音某对象/某规则若干小时</li>
 *   <li>POST /api/v1/strategy/health/unpin            取消静音</li>
 *   <li>GET  /api/v1/strategy/health/verdicts         判定流水（含事后回填结果）</li>
 *   <li>GET  /api/v1/strategy/health/accuracy         规则准确率</li>
 *   <li>POST /api/v1/strategy/health/run              手动跑一轮 V3 体检</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/health")
public class HealthController {

    private final HealthQueryService queryService;

    public HealthController(HealthQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping("/rules")
    public ApiResponse<List<Map<String, Object>>> rules() {
        return ApiResponse.ok(queryService.ruleCatalog());
    }

    @GetMapping("/coins")
    public ApiResponse<List<HealthQueryService.ObjectView>> coins() {
        return ApiResponse.ok(queryService.coins());
    }

    @GetMapping("/coins/{instId}")
    public ApiResponse<HealthQueryService.ObjectView> coin(@PathVariable String instId) {
        return ApiResponse.ok(queryService.coin(instId));
    }

    @GetMapping("/bots")
    public ApiResponse<List<HealthQueryService.ObjectView>> bots() {
        return ApiResponse.ok(queryService.bots());
    }

    @GetMapping("/bots/{algoId}")
    public ApiResponse<HealthQueryService.ObjectView> bot(@PathVariable String algoId) {
        return ApiResponse.ok(queryService.bot(algoId));
    }

    @GetMapping("/system")
    public ApiResponse<Map<String, Object>> system() {
        return ApiResponse.ok(queryService.system());
    }

    @GetMapping("/verdicts")
    public ApiResponse<List<Map<String, Object>>> verdicts(@RequestParam(required = false) String objectKind,
            @RequestParam(required = false) String objectId, @RequestParam(required = false) String rule,
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(queryService.verdicts(objectKind, objectId, rule, limit));
    }

    @GetMapping("/accuracy")
    public ApiResponse<List<Map<String, Object>>> accuracy(@RequestParam(defaultValue = "30") int days) {
        return ApiResponse.ok(queryService.accuracy(days));
    }

    /**
     * 人工静音：把该对象（或该对象下的某条规则）压制到 WATCH 为止，直到指定小时数之后。
     *
     * <p>hours 必须 > 0：静音没有永久档，永久静音等于删掉这条规则。</p>
     */
    @PostMapping("/pin")
    public ApiResponse<Map<String, Object>> pin(@RequestParam String objectKind, @RequestParam String objectId,
            @RequestParam(required = false) String rule, @RequestParam(defaultValue = "24") int hours,
            @RequestParam(required = false) String by) {
        int pinned = queryService.pin(objectKind, objectId, rule, hours, by);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("objectKind", objectKind);
        body.put("objectId", objectId);
        body.put("rule", rule);
        body.put("hours", hours);
        body.put("pinned", pinned);
        return ApiResponse.ok(body);
    }

    /** 取消静音。rule 为空时清掉该对象下全部规则的静音。 */
    @PostMapping("/unpin")
    public ApiResponse<Map<String, Object>> unpin(@RequestParam String objectKind, @RequestParam String objectId,
            @RequestParam(required = false) String rule) {
        int cleared = queryService.unpin(objectKind, objectId, rule);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("objectKind", objectKind);
        body.put("objectId", objectId);
        body.put("rule", rule);
        body.put("cleared", cleared);
        return ApiResponse.ok(body);
    }

    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run() {
        HealthRunService.RunResult result = queryService.run();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("coins", result.coins());
        body.put("bots", result.bots());
        body.put("rules", result.rules());
        body.put("critical", result.critical());
        body.put("warn", result.warn());
        body.put("warnEffective", result.warnEffective());
        body.put("watch", result.watch());
        body.put("unknown", result.unknown());
        body.put("blocking", result.blocking());
        body.put("durationMs", result.durationMs());
        body.put("summary", result.summary());
        return ApiResponse.ok(body);
    }
}