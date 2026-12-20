package com.okexalpha.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.strategy.health.HealthQueryService;
import com.okexalpha.service.strategy.health.HealthRunService;
import com.okexalpha.service.strategy.health.PositionDisposalService;
import com.okexalpha.service.strategy.health.RunningHealthService;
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
 *   <li>GET  /api/v1/strategy/health/positions        真实持仓处置清单</li>
 *   <li>GET  /api/v1/strategy/health/positions/{instId} 单币处置建议</li>
 *   <li>POST /api/v1/strategy/health/positions/{instId}/dispose 平掉一笔真实持仓</li>
 *   <li>POST /api/v1/strategy/health/bots/{algoId}/stop  停掉一台马丁机器人</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/health")
public class HealthController {

    private final HealthQueryService queryService;
    private final PositionDisposalService disposalService;
    private final RunningHealthService runningHealthService;

    /** 测试与旧调用方保留的两参构造器；生产由 Spring 注入三参。 */
    public HealthController(HealthQueryService queryService, PositionDisposalService disposalService) {
        this(queryService, disposalService, null);
    }

    @Autowired
    public HealthController(HealthQueryService queryService, PositionDisposalService disposalService,
            RunningHealthService runningHealthService) {
        this.queryService = queryService;
        this.disposalService = disposalService;
        this.runningHealthService = runningHealthService;
    }

    @GetMapping("/rules")
    public ApiResponse<List<Map<String, Object>>> rules() {
        return ApiResponse.ok(queryService.ruleCatalog());
    }

    @GetMapping("/coins")
    public ApiResponse<List<HealthQueryService.ObjectView>> coins(@RequestParam(defaultValue = "all") String scope) {
        return ApiResponse.ok(queryService.coins(scope));
    }

    /** 旧调用方无参入口，等价于 scope=all。 */
    public ApiResponse<List<HealthQueryService.ObjectView>> coins() {
        return coins("all");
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

    /**
     * 真实持仓处置清单：交易所当前每一笔仓 + 体检结论 + 现在能不能被本工具平掉。
     *
     * <p>和平铺的健康度页面不同，这里只列「有仓位」的币——没有仓位的币谈不上处置。</p>
     */
    @GetMapping("/running")
    public ApiResponse<Map<String, Object>> running(@RequestParam(defaultValue = "all") String kind,
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(runningHealthService.running(kind, limit));
    }

    /** 单个运行项的健康详情 + 完整规则视图 + 收益曲线。 */
    @GetMapping("/running/detail")
    public ApiResponse<Map<String, Object>> runningDetail(@RequestParam String kind, @RequestParam String key) {
        return ApiResponse.ok(runningHealthService.detail(kind, key));
    }

    @GetMapping("/positions")
    public ApiResponse<List<PositionDisposalService.Suggestion>> positions() {
        return ApiResponse.ok(disposalService.suggestions());
    }

    /** 单币处置建议。 */
    @GetMapping("/positions/{instId}")
    public ApiResponse<PositionDisposalService.Suggestion> position(@PathVariable String instId) {
        return ApiResponse.ok(disposalService.suggestion(instId));
    }

    /**
     * 平掉一笔真实持仓。
     *
     * <p>{@code confirm} 必须等于 {@link PositionDisposalService#CONFIRM_CLOSE}；{@code force=true}
     * 只能绕过流动性闸，绕不过强平底线（距强平太近时工具拒绝执行，去交易所手工处理）。</p>
     */
    @PostMapping("/positions/{instId}/dispose")
    public ApiResponse<Map<String, Object>> dispose(@PathVariable String instId,
            @RequestParam(required = false) String posSide,
            @RequestParam String confirm,
            @RequestParam(required = false) Boolean force,
            @RequestParam(required = false) String operator,
            @RequestParam(required = false) String note) {
        return ApiResponse.ok(disposalService.dispose(instId, posSide, confirm, force, operator, note));
    }

    /**
     * 停掉一台马丁机器人：官方 stop 会撤掉全部加仓单并按市价卖掉剩余仓位，等同于平仓。
     *
     * <p>走这里而不是 {@code /strategy/bot/stop}，是因为这里停完会同步关掉本地账本并写动作流水。</p>
     */
    @PostMapping("/bots/{algoId}/stop")
    public ApiResponse<Map<String, Object>> stopBot(@PathVariable String algoId,
            @RequestParam String confirm,
            @RequestParam(required = false) String operator,
            @RequestParam(required = false) String note) {
        return ApiResponse.ok(disposalService.stopBot(algoId, confirm, operator, note));
    }
}
