package com.okexalpha.service.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.okexalpha.error.ConflictException;

/**
 * DailyDataRefreshService：提交内容 / 同日幂等 / force / 冲突降级 / 开关关闭。
 *
 * <p>纯单元测试：BackfillService mock，时钟注入，不启 Spring、不连库、不联网。</p>
 */
class DailyDataRefreshServiceTest {

    /** 2026-11-14 00:05 Asia/Shanghai。 */
    private static final long NOW = 1_794_585_900_000L;
    private static final long DAY = 86_400_000L;

    private BackfillService backfillService;
    private final AtomicLong clock = new AtomicLong(NOW);

    @BeforeEach
    void setUp() {
        backfillService = mock(BackfillService.class);
        when(backfillService.submitFundingRate(any()))
                .thenReturn(new BackfillService.JobSubmission(16052L, 537));
        when(backfillService.submitKlines(any()))
                .thenReturn(new BackfillService.JobSubmission(16053L, 1074));
    }

    private DailyDataRefreshService service(boolean enabled, int fundingDays, int klineDays) {
        return new DailyDataRefreshService(backfillService, enabled, fundingDays, klineDays,
                List.of("4H", "1D"), clock::get);
    }

    @Test
    @DisplayName("关闭时不提交任何作业")
    void disabled() {
        DailyDataRefreshService.Result r = service(false, 2, 3).runOnce(false);
        assertThat(r.ran()).isFalse();
        assertThat(r.skippedReason()).isEqualTo("disabled");
        verifyNoInteractions(backfillService);
    }

    @Test
    @DisplayName("正常一轮：资金费率回看 2 天、4H/1D 回看 3 天，两个作业都提交")
    void submitsBoth() {
        DailyDataRefreshService.Result r = service(true, 2, 3).runOnce(false);
        assertThat(r.ran()).isTrue();
        assertThat(r.fundingJobId()).isEqualTo(16052L);
        assertThat(r.fundingTasks()).isEqualTo(537);
        assertThat(r.klineJobId()).isEqualTo(16053L);
        assertThat(r.klineTasks()).isEqualTo(1074);

        ArgumentCaptor<FundingBackfillRequest> f = ArgumentCaptor.forClass(FundingBackfillRequest.class);
        verify(backfillService).submitFundingRate(f.capture());
        assertThat(f.getValue().instType()).isEqualTo("SWAP");
        assertThat(f.getValue().instIds()).isNull();
        assertThat(f.getValue().startMs()).isEqualTo(NOW - 2 * DAY);
        assertThat(f.getValue().endMs()).isNull();

        ArgumentCaptor<KlineBackfillRequest> k = ArgumentCaptor.forClass(KlineBackfillRequest.class);
        verify(backfillService).submitKlines(k.capture());
        assertThat(k.getValue().instType()).isEqualTo("SWAP");
        assertThat(k.getValue().instIds()).isNull();
        assertThat(k.getValue().bars()).containsExactly("4H", "1D");
        assertThat(k.getValue().klineTypes()).containsExactly("CANDLE");
        assertThat(k.getValue().startMs()).isEqualTo(NOW - 3 * DAY);
    }

    @Test
    @DisplayName("同一交易日第二次触发跳过；force=true 才重新提交")
    void sameDayIdempotent() {
        DailyDataRefreshService svc = service(true, 2, 3);
        assertThat(svc.runOnce(false).ran()).isTrue();

        DailyDataRefreshService.Result again = svc.runOnce(false);
        assertThat(again.ran()).isFalse();
        assertThat(again.skippedReason()).isEqualTo("already-ran");
        verify(backfillService, times(1)).submitFundingRate(any());
        verify(backfillService, times(1)).submitKlines(any());

        assertThat(svc.runOnce(true).ran()).isTrue();
        verify(backfillService, times(2)).submitFundingRate(any());
    }

    @Test
    @DisplayName("跨日后可以再跑一次")
    void nextDayRunsAgain() {
        DailyDataRefreshService svc = service(true, 2, 3);
        assertThat(svc.runOnce(false).ran()).isTrue();
        clock.addAndGet(DAY);
        assertThat(svc.runOnce(false).ran()).isTrue();
        verify(backfillService, times(2)).submitFundingRate(any());
    }

    @Test
    @DisplayName("上游已有同区间作业（409）不抛出，另一条照常提交")
    void conflictDegrades() {
        when(backfillService.submitFundingRate(any()))
                .thenThrow(new ConflictException("all 537 task(s) are already pending or running"));
        DailyDataRefreshService.Result r = service(true, 2, 3).runOnce(false);
        assertThat(r.ran()).isTrue();
        assertThat(r.fundingJobId()).isNull();
        assertThat(r.klineJobId()).isEqualTo(16053L);
        assertThat(r.note()).contains("资金费率已在跑");
    }

    @Test
    @DisplayName("两边都被在途作业占住：仍然算跑完（当天不再重试），状态可见")
    void conflictBoth() {
        when(backfillService.submitFundingRate(any())).thenThrow(new ConflictException("funding busy"));
        when(backfillService.submitKlines(any())).thenThrow(new ConflictException("kline busy"));
        DailyDataRefreshService svc = service(true, 2, 3);
        DailyDataRefreshService.Result r = svc.runOnce(false);
        assertThat(r.ran()).isTrue();
        assertThat(r.note()).contains("资金费率已在跑").contains("K 线已在跑");
        assertThat(svc.status().ranToday()).isTrue();
        assertThat(svc.status().lastNote()).contains("funding busy");
    }

    @Test
    @DisplayName("回看天数为 0 时夹到 1 天")
    void lookbackFloor() {
        service(true, 0, 0).runOnce(false);
        ArgumentCaptor<FundingBackfillRequest> f = ArgumentCaptor.forClass(FundingBackfillRequest.class);
        verify(backfillService).submitFundingRate(f.capture());
        assertThat(f.getValue().startMs()).isEqualTo(NOW - DAY);
    }

    @Test
    @DisplayName("scheduledRun 在关闭时不提交")
    void scheduledDisabled() {
        service(false, 2, 3).scheduledRun();
        verify(backfillService, never()).submitFundingRate(any());
    }

    @Test
    @DisplayName("scheduledRun 吞掉异常，不把调度器带停")
    void scheduledSwallows() {
        when(backfillService.submitFundingRate(any())).thenThrow(new IllegalStateException("boom"));
        DailyDataRefreshService svc = service(true, 2, 3);
        svc.scheduledRun();
        assertThat(svc.status().lastNote()).contains("每日数据保鲜失败").contains("boom");
    }
}
