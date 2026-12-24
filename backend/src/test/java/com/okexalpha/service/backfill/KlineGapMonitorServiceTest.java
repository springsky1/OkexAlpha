package com.okexalpha.service.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.okexalpha.repository.KlineRepository;

class KlineGapMonitorServiceTest {

    private static final long HOUR = 3_600_000L;
    private static final long NOW = 1_797_860_000_000L;

    @Test
    void scanAggregatesGapsAndLatestTs() {
        KlineRepository repo = mock(KlineRepository.class);
        when(repo.gapsInWindow(eq("CANDLE"), eq("5m"), anyLong(), anyLong(), eq(300_000L), eq(true)))
                .thenReturn(List.of(
                        new KlineRepository.GapSegment("BTC-USDT-SWAP", NOW - 30 * 300_000L, NOW - 29 * 300_000L, 4L),
                        new KlineRepository.GapSegment("ETH-USDT-SWAP", NOW - 10 * 300_000L, NOW - 9 * 300_000L, 2L)));
        when(repo.latestTsInWindow(eq("CANDLE"), eq("5m"), anyLong(), anyLong(), eq(true)))
                .thenReturn(NOW - 300_000L);
        KlineGapMonitorService svc = new KlineGapMonitorService(repo, true, 24, List.of("5m"), List.of("CANDLE"));

        KlineGapMonitorService.BarReport report = svc.scan("5m", "CANDLE", NOW - 24 * HOUR, NOW, 10);

        assertThat(report.gaps()).isEqualTo(2);
        assertThat(report.coins()).isEqualTo(2);
        assertThat(report.missed()).isEqualTo(6L);
        assertThat(report.latestTs()).isEqualTo(NOW - 300_000L);
        assertThat(report.worst()).hasSize(2);
        assertThat(report.worst().get(0).instId()).isEqualTo("BTC-USDT-SWAP");
        assertThat(report.worst().get(0).missed()).isEqualTo(4L);
        assertThat(report.worst().get(0).gapFrom()).isEqualTo(NOW - 29 * 300_000L);
        assertThat(report.worst().get(0).gapTo()).isEqualTo(NOW - 30 * 300_000L);
    }

    @Test
    void runScanStoresLastScanAndCountsCombosWithGaps() {
        KlineRepository repo = mock(KlineRepository.class);
        when(repo.gapsInWindow(eq("CANDLE"), eq("5m"), anyLong(), anyLong(), anyLong(), eq(true)))
                .thenReturn(List.of(
                        new KlineRepository.GapSegment("BTC-USDT-SWAP", NOW - 900_000L, NOW - 600_000L, 1L)));
        when(repo.gapsInWindow(eq("MARK"), eq("5m"), anyLong(), anyLong(), anyLong(), eq(true)))
                .thenReturn(List.of());
        when(repo.latestTsInWindow(eq("CANDLE"), eq("5m"), anyLong(), anyLong(), eq(true))).thenReturn(NOW);
        when(repo.latestTsInWindow(eq("MARK"), eq("5m"), anyLong(), anyLong(), eq(true))).thenReturn(NOW);
        KlineGapMonitorService svc = new KlineGapMonitorService(repo, true, 24, List.of("5m"),
                List.of("CANDLE", "MARK"));

        KlineGapMonitorService.ScanStatus status = svc.runScan(NOW);

        assertThat(status.combosWithGaps()).isEqualTo(1);
        assertThat(status.fromMs()).isEqualTo(NOW - 24 * HOUR);
        assertThat(status.reports()).containsKeys("CANDLE 5m", "MARK 5m");
        assertThat(svc.lastScan()).isSameAs(status);
        assertThat(status.reports().get("CANDLE 5m").gaps()).isEqualTo(1);
        assertThat(status.reports().get("MARK 5m").gaps()).isZero();
    }
}
