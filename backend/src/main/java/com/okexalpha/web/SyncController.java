package com.okexalpha.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.okexalpha.service.BasicSyncService;
import com.okexalpha.service.InstrumentSyncService;
import com.okexalpha.service.StatusService;
import com.okexalpha.service.backfill.DailyDataRefreshService;
import com.okexalpha.service.backfill.IncrementalSyncService;
import com.okexalpha.service.backfill.MarketSweepService;
import com.okexalpha.service.sync.PositionTierService;
import com.okexalpha.web.dto.ApiResponse;
import com.okexalpha.web.dto.SyncRequests.BasicSyncRequest;
import com.okexalpha.web.dto.SyncRequests.InstrumentSyncRequest;
import com.okexalpha.web.dto.SyncRequests.PositionTierRunRequest;

@RestController
@RequestMapping("/api/v1/sync")
public class SyncController {

    private final InstrumentSyncService instrumentSyncService;
    private final BasicSyncService basicSyncService;
    private final StatusService statusService;
    private final IncrementalSyncService incrementalSyncService;
    private final DailyDataRefreshService dailyDataRefreshService;
    private final PositionTierService positionTierService;
    private final MarketSweepService marketSweepService;

    public SyncController(InstrumentSyncService instrumentSyncService, BasicSyncService basicSyncService,
            StatusService statusService, IncrementalSyncService incrementalSyncService,
            DailyDataRefreshService dailyDataRefreshService, PositionTierService positionTierService,
            MarketSweepService marketSweepService) {
        this.instrumentSyncService = instrumentSyncService;
        this.basicSyncService = basicSyncService;
        this.statusService = statusService;
        this.incrementalSyncService = incrementalSyncService;
        this.dailyDataRefreshService = dailyDataRefreshService;
        this.positionTierService = positionTierService;
        this.marketSweepService = marketSweepService;
    }

    @PostMapping("/instruments")
    public ApiResponse<InstrumentSyncService.SyncResult> syncInstruments(
            @RequestBody(required = false) InstrumentSyncRequest request) {
        InstrumentSyncRequest body = request == null
                ? new InstrumentSyncRequest(null, null, null)
                : request;
        return ApiResponse.ok(instrumentSyncService.sync(body.instTypes(), body.includeOptions(), body.families()));
    }

    @PostMapping("/basic")
    public ApiResponse<BasicSyncService.BasicSyncResult> syncBasic(
            @RequestBody(required = false) BasicSyncRequest request) {
        BasicSyncRequest body = request == null
                ? new BasicSyncRequest(null, null, null, null, null, null, null, null, null, null, null, null)
                : request;
        return ApiResponse.ok(basicSyncService.sync(body));
    }

    @GetMapping("/status")
    public ApiResponse<StatusService.StatusSnapshot> status() {
        return ApiResponse.ok(statusService.snapshot());
    }

    /** 定时增量补数据的配置与水位概览（不写库，前端卡片用）。 */
    @GetMapping("/incremental")
    public ApiResponse<IncrementalSyncService.Status> incrementalStatus() {
        return ApiResponse.ok(incrementalSyncService.status());
    }

    /** 手动触发一轮增量补数据（与定时任务共用同一套防重入与跳过规则）。 */
    @PostMapping("/incremental/run")
    public ApiResponse<IncrementalSyncService.RunResult> runIncremental() {
        return ApiResponse.ok(incrementalSyncService.runOnce());
    }

    /** 每日数据保鲜（资金费率 + 4H/1D K 线）的配置与最近一次结果。 */
    @GetMapping("/daily-refresh")
    public ApiResponse<DailyDataRefreshService.Status> dailyRefreshStatus() {
        return ApiResponse.ok(dailyDataRefreshService.status());
    }

    /**
     * 手动触发一次每日数据保鲜。
     *
     * @param force 默认 false：同一交易日已跑过则跳过；true 忽略该判断（上游 task 去重仍生效）
     */
    @PostMapping("/daily-refresh/run")
    public ApiResponse<DailyDataRefreshService.Result> runDailyRefresh(
            @RequestParam(required = false, defaultValue = "false") boolean force) {
        return ApiResponse.ok(dailyDataRefreshService.runOnce(force));
    }

    /** 仓位档位（阶梯 MMR）的落库现状：族数、最近刷新时间、总行数。不写库、不打上游。 */
    @GetMapping("/position-tiers")
    public ApiResponse<PositionTierService.Status> positionTiersStatus() {
        return ApiResponse.ok(positionTierService.status());
    }

    /** 全市场 K 线滚动补齐的配置与最近一次提交结果（不写库、不打上游）。 */
    @GetMapping("/market-sweep")
    public ApiResponse<MarketSweepService.Status> marketSweepStatus() {
        return ApiResponse.ok(marketSweepService.status());
    }

    /**
     * 手动触发一轮全市场补齐（与定时任务共用同一套防重入与跳过规则）。
     *
     * @param force 默认 false：距上一轮不足 interval-ms 则跳过；true 忽略该判断
     */
    @PostMapping("/market-sweep/run")
    public ApiResponse<MarketSweepService.Result> runMarketSweep(
            @RequestParam(required = false, defaultValue = "false") boolean force) {
        return ApiResponse.ok(marketSweepService.runOnce(force));
    }

    /**
     * 手动刷新仓位档位。
     *
     * @param request instFamilies 为空 = 刷新 okx_instrument 里全部在架永续的族（instId 也可，按去 -SWAP 归一）
     */
    @PostMapping("/position-tiers/run")
    public ApiResponse<PositionTierService.RefreshResult> runPositionTiers(
            @RequestBody(required = false) PositionTierRunRequest request) {
        if (request == null || request.instFamilies() == null || request.instFamilies().isEmpty()) {
            return ApiResponse.ok(positionTierService.runOnce(false));
        }
        return ApiResponse.ok(positionTierService.refreshFamilies(request.instFamilies()));
    }
}
