package com.okexalpha.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

import com.okexalpha.config.OkxProperties;
import com.okexalpha.domain.BacktestResultRow;
import com.okexalpha.domain.BacktestRunRow;
import com.okexalpha.service.strategy.BacktestService;
import com.okexalpha.strategy.engine.ParamPresets;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.BacktestRequest;
import com.okexalpha.web.dto.PageArgs;

/**
 * 回测接口（阶段 C / P1，纯本地计算，不下单）。
 *
 * <ul>
 *   <li>POST /backtests                       提交批次（202）</li>
 *   <li>GET  /backtests                       批次列表</li>
 *   <li>GET  /backtests/presets               参数范围预设（保守/均衡/激进/OKX合约马丁）与上限</li>
 *   <li>GET  /backtests/{id}                  批次详情（含 Top 结果与冠军）</li>
 *   <li>GET  /backtests/{id}/results          参数组合排行</li>
 *   <li>GET  /backtests/{id}/results/{rid}/coins  某组合的逐币明细</li>
 *   <li>GET  /backtests/{id}/trades?resultId= 逐笔成交（冠军组合有数据）</li>
 *   <li>GET  /backtests/{id}/results/{rid}/equity 资金曲线</li>
 *   <li>POST /backtests/{id}/cancel           取消</li>
 *   <li>POST /backtests/{id}/promote          提升为候选策略（写 okx_strategy）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/strategy/backtests")
public class StrategyBacktestController {

    private final BacktestService backtestService;
    private final OkxProperties properties;

    public StrategyBacktestController(BacktestService backtestService, OkxProperties properties) {
        this.backtestService = backtestService;
        this.properties = properties;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> submit(@RequestBody(required = false) BacktestRequest request) {
        long runId = backtestService.submit(request == null
                ? new BacktestRequest(null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null)
                : request);
        BacktestRunRow run = backtestService.detail(runId).get("run") instanceof BacktestRunRow row ? row : null;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("coinTotal", run == null ? null : run.coinTotal());
        body.put("combosTotal", run == null ? null : run.combosTotal());
        body.put("status", run == null ? "PENDING" : run.status());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(body));
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> list(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Integer offset) {
        PageArgs page = PageArgs.of(limit, offset, 20, 200);
        return ApiResponse.ok(backtestService.runs(page.limit(), page.offset()));
    }

    /**
     * 参数范围预设目录，附当前上限：前端 chips 与提交前的组合数提示都基于这份数据。
     *
     * <p>注意：预设组合数只按 6 个维度精确计算。{@code limits.maxCombos = 0} 表示组合数不设上限
     * （提交时 requested 超过网格规模才按全网格跑）；只有网格展开护栏 {@code ParamRanges.DEFAULT_EXPAND_LIMIT}
     * （100000 组）会截断，并在批次 requestJson 里标记 {@code rangeTruncated=true}。</p>
     *
     * <p>每项带 {@code bot}：{@code LOCAL} = 本地回放（逐层递推加仓），{@code CONTRACT_DCA} = OKX 官方合约马丁
     * 机器人口径（首层等差加仓 + 每层平台最小张数）。前端据此在选预设时自动同步「回测形态」。</p>
     */
    @GetMapping("/presets")
    public ApiResponse<Map<String, Object>> presets() {
        List<Map<String, Object>> presets = new ArrayList<>();
        for (ParamPresets preset : ParamPresets.catalog()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", preset.key());
            item.put("label", preset.label());
            item.put("note", preset.note());
            item.put("ranges", preset.ranges());
            item.put("combos", preset.combos());
            item.put("bot", preset.bot().name());
            presets.add(item);
        }
        Map<String, Object> limits = new LinkedHashMap<>();
        // 0 = 不限制：前端据此放开输入框上限，不要当成"最多 0 组"
        limits.put("maxCombos", properties.strategy().backtest().maxCombos());
        limits.put("defaultSampleSize", properties.strategy().backtest().defaultSampleSize());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("presets", presets);
        body.put("limits", limits);
        return ApiResponse.ok(body);
    }

    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long id) {
        return ApiResponse.ok(backtestService.detail(id));
    }

    /**
     * 参数组合排行。默认 50 条，上限 5000：落库已不截断（一批次可有上万行），
     * 这里只是响应体护栏，不是"只存了 300 行"。
     */
    @GetMapping("/{id}/results")
    public ApiResponse<List<BacktestResultRow>> results(@PathVariable long id,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(backtestService.results(id, PageArgs.of(limit, null, 50, 5000).limit()));
    }

    @GetMapping("/{id}/results/{resultId}/coins")
    public ApiResponse<List<BacktestResultRow>> coinResults(@PathVariable long id, @PathVariable long resultId,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(backtestService.coinResults(id, resultId, PageArgs.of(limit, null, 100, 500).limit()));
    }

    @GetMapping("/{id}/trades")
    public ApiResponse<List<Map<String, Object>>> trades(@PathVariable long id,
            @RequestParam(required = false) Long resultId, @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(backtestService.trades(id, resultId, PageArgs.of(limit, null, 200, 2000).limit()));
    }

    @GetMapping("/{id}/results/{resultId}/equity")
    public ApiResponse<List<Map<String, Object>>> equity(@PathVariable long id, @PathVariable long resultId,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(backtestService.equity(id, resultId, PageArgs.of(limit, null, 1000, 5000).limit()));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable long id) {
        return ApiResponse.ok(backtestService.cancel(id));
    }

    @PostMapping("/{id}/promote")
    public ApiResponse<Map<String, Object>> promote(@PathVariable long id,
            @RequestParam(required = false) Long resultId, @RequestParam(required = false) String name,
            @RequestParam(required = false) String note) {
        return ApiResponse.ok(backtestService.promote(id, resultId, name, note));
    }
}
