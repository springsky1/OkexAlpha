package com.okexalpha.service.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
 * MarketSweepService：全池提交参数 / 间隔节流 / force / 冲突降级 / 开关关闭 / 防重入。
 *
 * <p>纯单元测试：BackfillService mock，时钟注入，不启 Spring、不连库、不联网。</p>
 */
class MarketSweepServiceTest {

    /** 2026-12-12 12:00 Asia/Shanghai。 */
    private static final long NOW = 1_797_048_000_000L;
    private static final long HOUR = 3_600_000L;

    private BackfillService backfillService;
    private final AtomicLong clock = new AtomicLong(NOW);

    @BeforeEach
    void setUp() {
        backfillService = mock(BackfillService.class);
        when(backfillService.submitKlines(any()))
                .thenReturn(new BackfillService.JobSubmission(51990L, 2));
    }

    private MarketSweepService service(boolean enabled) {
        return new MarketSweepService(backfillService, enabled, 6 * HOUR, 8 * HOUR, "SWAP",
                List.of("5m", "15m", "1H", "4H", "1D"), List.of("CANDLE"), clock::get);
    }

    @Test
    @DisplayName("关闭时不提交作业，也不打上游")
    void disabled() {
        MarketSweepService.Result r = service(false).runOnce(false);
        assertThat(r.ran()).isFalse();
        assertThat(r.skippedReason()).isEqualTo("disabled");
        verifyNoInteractions(backfillService);
    }

    @Test
    @DisplayName("开启时提交一个全池 SWAP 作业：instIds 为空、回看 8h、5 个周期")
    void submitsWholeMarket() {
        MarketSweepService.Result r = service(true).runOnce(false);
        assertThat(r.ran()).isTrue();
        assertThat(r.jobId()).isEqualTo(51990L);
        assertThat(r.taskTotal()).isEqualTo(10);
        assertThat(r.lookbackMs()).isEqualTo(8 * HOUR);

        ArgumentCaptor<KlineBackfillRequest> captor = ArgumentCaptor.forClass(KlineBackfillRequest.class);
        verify(backfillService, org.mockito.Mockito.times(5)).submitKlines(captor.capture());
        KlineBackfillRequest req = captor.getAllValues().get(0);
        assertThat(req.instType()).isEqualTo("SWAP");
        assertThat(req.instIds()).isNull();
        assertThat(req.bars()).containsExactly("5m");
        assertThat(req.klineTypes()).containsExactly("CANDLE");
        assertThat(req.startMs()).isEqualTo(NOW - 8 * HOUR);
        assertThat(req.endMs()).isNull();
    }

    @Test
    @DisplayName("距上一轮不足间隔则跳过；force=true 才重新提交")
    void throttled() {
        MarketSweepService svc = service(true);
        assertThat(svc.runOnce(false).ran()).isTrue();

        clock.addAndGet(HOUR);
        MarketSweepService.Result again = svc.runOnce(false);
        assertThat(again.ran()).isFalse();
        assertThat(again.skippedReason()).isEqualTo("too-soon");
        assertThat(again.jobId()).isEqualTo(51990L);

        MarketSweepService.Result forced = svc.runOnce(true);
        assertThat(forced.ran()).isTrue();
        verify(backfillService, org.mockito.Mockito.times(10)).submitKlines(any());
    }

    @Test
    @DisplayName("任务已在途（ConflictException）降级为 skipped，不抛异常")
    void conflictDegrades() {
        when(backfillService.submitKlines(any())).thenThrow(new ConflictException("KLINE:1m:BTC-USDT-SWAP:1m 已在途"));
        MarketSweepService.Result r = service(true).runOnce(false);
        assertThat(r.ran()).isFalse();
        assertThat(r.skippedReason()).isEqualTo("conflict");
        assertThat(r.note()).startsWith("任务已在途");
        assertThat(service(true).status().enabled()).isTrue();
    }

    @Test
    @DisplayName("远端新币尚未入本地目录时，扫市仍按本地 SWAP 类型展开")
    void remoteOnlyInstrumentDoesNotBreakSweep() {
        MarketSweepService svc = new MarketSweepService(backfillService, true, 6 * HOUR, 8 * HOUR, "SWAP",
                List.of("5m"), List.of("CANDLE"), clock::get,
                () -> java.util.Map.of("ANDD-USDT-SWAP", true));

        MarketSweepService.Result r = svc.runOnce(false);

        assertThat(r.ran()).isTrue();
        ArgumentCaptor<KlineBackfillRequest> captor = ArgumentCaptor.forClass(KlineBackfillRequest.class);
        verify(backfillService).submitKlines(captor.capture());
        KlineBackfillRequest req = captor.getValue();
        assertThat(req.instIds()).isNull();
        assertThat(req.instType()).isEqualTo("SWAP");
    }

    @Test
    @DisplayName("实时清单刷新失败（空表）时仍按本地清单扫市，不阻塞")
    void fallsBackToLocalListWhenRefreshFails() {
        MarketSweepService svc = new MarketSweepService(backfillService, true, 6 * HOUR, 8 * HOUR, "SWAP",
                List.of("5m"), List.of("CANDLE"), clock::get, java.util.Map::of);

        MarketSweepService.Result r = svc.runOnce(false);

        assertThat(r.ran()).isTrue();
        ArgumentCaptor<KlineBackfillRequest> captor = ArgumentCaptor.forClass(KlineBackfillRequest.class);
        verify(backfillService).submitKlines(captor.capture());
        assertThat(captor.getValue().instIds()).isNull();
        assertThat(captor.getValue().instType()).isEqualTo("SWAP");
    }

    @Test
    @DisplayName("按周期回看：1m 7天、5m 14天、未列出周期回退兜底")
    void perBarLookback() {
        MarketSweepService svc = new MarketSweepService(backfillService, true, 6 * HOUR, 8 * HOUR,
                java.util.Map.of("1m", 7 * 24 * HOUR, "5m", 14 * 24 * HOUR), "SWAP",
                List.of("1m", "5m", "15m"), List.of("CANDLE"), clock::get, java.util.Map::of);

        MarketSweepService.Result r = svc.runOnce(false);

        assertThat(r.ran()).isTrue();
        ArgumentCaptor<KlineBackfillRequest> captor = ArgumentCaptor.forClass(KlineBackfillRequest.class);
        verify(backfillService, org.mockito.Mockito.times(3)).submitKlines(captor.capture());
        List<KlineBackfillRequest> reqs = captor.getAllValues();
        assertThat(reqs.get(0).bars()).containsExactly("1m");
        assertThat(reqs.get(0).startMs()).isEqualTo(NOW - 7 * 24 * HOUR);
        assertThat(reqs.get(1).bars()).containsExactly("5m");
        assertThat(reqs.get(1).startMs()).isEqualTo(NOW - 14 * 24 * HOUR);
        assertThat(reqs.get(2).bars()).containsExactly("15m");
        assertThat(reqs.get(2).startMs()).isEqualTo(NOW - 8 * HOUR);
        assertThat(svc.status().lookbackMsByBar()).containsEntry("1m", 7 * 24 * HOUR);
    }

    @Test
    @DisplayName("lookback-ms-by-bar 字符串解析：合法项保留、非法项忽略")
    void parsesBarMsMap() {
        java.util.Map<String, Long> m = MarketSweepService.parseBarMsMap(
                "1m:604800000, 5m:1209600000,bad,15m:x,1H:-1");
        assertThat(m).containsOnlyKeys("1m", "5m");
        assertThat(m.get("1m")).isEqualTo(604_800_000L);
        assertThat(MarketSweepService.parseBarMsMap("").isEmpty()).isTrue();
        assertThat(MarketSweepService.parseBarMsMap(null).isEmpty()).isTrue();
    }

    @Test
    @DisplayName("状态里的配置原样回显")
    void statusEchoesConfig() {
        MarketSweepService.Status s = service(true).status();
        assertThat(s.enabled()).isTrue();
        assertThat(s.intervalMs()).isEqualTo(6 * HOUR);
        assertThat(s.lookbackMs()).isEqualTo(8 * HOUR);
        assertThat(s.instType()).isEqualTo("SWAP");
        assertThat(s.bars()).containsExactly("5m", "15m", "1H", "4H", "1D");
        assertThat(s.lastRunAtMs()).isNull();
        assertThat(s.lastNote()).isEqualTo("尚未运行");
    }
}