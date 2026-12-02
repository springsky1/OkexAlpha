package com.okexalpha.service.strategy.running;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.okexalpha.domain.RunningEquityRecord;
import com.okexalpha.repository.RunningEquityRepository;

/**
 * 采样任务的口径测试：没运行项不写、N 项写 N 行、同时间戳不覆盖、超期清理。
 *
 * <p>「同时间戳不覆盖」在这里靠 DO NOTHING 保证，所以测试断言的是仓库的 insertAll 契约与唯一键语义，
 * 而不是采样器自己去做去重——采样器不做去重，去重是数据库唯一键的事。</p>
 */
class RunningEquitySamplerTest {

    private RunningOrderService runningOrderService;
    private RunningEquityRepository runningEquityRepository;
    private RunningEquitySampler sampler;

    @BeforeEach
    void setUp() {
        runningOrderService = mock(RunningOrderService.class);
        runningEquityRepository = mock(RunningEquityRepository.class);
        sampler = new RunningEquitySampler(runningOrderService, runningEquityRepository, 30);
    }

    @Test
    @DisplayName("没有运行项时一行都不写，但保留期清理照常执行")
    void noItemsWritesNothing() {
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200)).willReturn(List.of());

        sampler.sample();

        verify(runningEquityRepository, never()).insertAll(anyList());
        verify(runningEquityRepository, never()).insert(any());
        // 空仓不等于不清理：否则长期没有运行项时旧采样点会被无限保留
        verify(runningEquityRepository).deleteOlderThan(anyLong());
    }

    @Test
    @DisplayName("2 个运行项写 2 行，且时间是同一个采样时刻")
    void twoItemsWriteTwoRows() {
        List<Map<String, Object>> items = List.of(
                card("perp", "BTC-USDT-SWAP|long", 100d, 112.5d),
                card("shadow", "strategy-7", 200d, 240d));
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200)).willReturn(items);
        given(runningOrderService.toEquityRecords(eq(items), anyLong()))
                .willReturn(List.of(
                        new RunningEquityRecord("PERP", "BTC-USDT-SWAP|long", 1_700_000_000_000L,
                                112.5d, 100d, null, 12.5d, 12.5d, 12.5d),
                        new RunningEquityRecord("SHADOW", "strategy-7", 1_700_000_000_000L,
                                240d, 200d, 10d, 30d, 40d, 20d)));

        sampler.sample();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<RunningEquityRecord>> captor = ArgumentCaptor.forClass(List.class);
        verify(runningEquityRepository).insertAll(captor.capture());
        assertThat(captor.getValue()).hasSize(2);
        assertThat(captor.getValue()).extracting(RunningEquityRecord::itemKind)
                .containsExactly("PERP", "SHADOW");
        // 同一轮的采样点共用同一个 tsMs：否则同一时刻的三类会被画成不同时刻，曲线对不齐
        assertThat(captor.getValue()).extracting(RunningEquityRecord::tsMs)
                .containsOnly(1_700_000_000_000L);
    }

    @Test
    @DisplayName("取数失败时只 log.warn，并仍然执行保留期清理")
    void sampleFailureStillPurges() {
        given(runningOrderService.runningItems(any(), any(Integer.class)))
                .willThrow(new RuntimeException("upstream down"));

        sampler.sample();

        verify(runningEquityRepository, never()).insertAll(anyList());
        verify(runningEquityRepository).deleteOlderThan(anyLong());
    }

    @Test
    @DisplayName("写库失败不外抛，清理照常")
    void writeFailureDoesNotEscape() {
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200))
                .willReturn(List.of(card("perp", "K", 1d, 2d)));
        given(runningOrderService.toEquityRecords(any(), anyLong()))
                .willReturn(List.of(new RunningEquityRecord("PERP", "K", 1L, 2d, 1d, null, 1d, 1d, 100d)));
        given(runningEquityRepository.insertAll(anyList()))
                .willThrow(new IllegalStateException("db down"));

        sampler.sample();

        verify(runningEquityRepository).deleteOlderThan(anyLong());
    }

    @Test
    @DisplayName("超期清理：按保留天数算截止点，天数 <=0 表示不清理")
    void retentionCutOffMath() {
        long now = 1_700_000_000_000L;

        assertThat(RunningEquitySampler.retentionCutOff(now, 30)).isEqualTo(now - 30L * 86_400_000L);
        assertThat(RunningEquitySampler.retentionCutOff(now, 1)).isEqualTo(now - 86_400_000L);
        assertThat(RunningEquitySampler.retentionCutOff(now, 0)).isEqualTo(Long.MIN_VALUE);
        assertThat(RunningEquitySampler.retentionCutOff(now, -5)).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    @DisplayName("清理用的是保留期截止点：30 天前的点被删，30 天内的不删")
    void purgeUsesThirtyDayCutOff() {
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200))
                .willReturn(List.of(card("perp", "K", 1d, 2d)));
        given(runningOrderService.toEquityRecords(any(), anyLong()))
                .willReturn(List.of(new RunningEquityRecord("PERP", "K", 1L, 2d, 1d, null, 1d, 1d, 100d)));

        long before = System.currentTimeMillis();
        sampler.sample();
        long after = System.currentTimeMillis();

        ArgumentCaptor<Long> cutOff = ArgumentCaptor.forClass(Long.class);
        verify(runningEquityRepository).deleteOlderThan(cutOff.capture());
        assertThat(cutOff.getValue()).isBetween(before - 30L * 86_400_000L, after - 30L * 86_400_000L);
    }

@Test
    @DisplayName("手动同步：sampleNow 写了几行就报几行，并带上采样时刻")
    void sampleNowReportsWrittenRows() {
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200))
                .willReturn(List.of(card("perp", "K", 1d, 2d)));
        given(runningOrderService.toEquityRecords(any(), anyLong()))
                .willReturn(List.of(new RunningEquityRecord("PERP", "K", 1L, 2d, 1d, null, 1d, 1d, 100d)));
        given(runningEquityRepository.insertAll(anyList())).willReturn(new int[] { 1 });

        long before = System.currentTimeMillis();
        RunningEquitySampler.SampleTick tick = sampler.sampleNow();
        long after = System.currentTimeMillis();

        assertThat(tick.written()).isEqualTo(1);
        assertThat(tick.tsMs()).isBetween(before, after);
    }

    @Test
    @DisplayName("手动同步遇到空仓：written=0，但仍返回采样时刻并照常清理")
    void sampleNowWithNoItemsReportsZero() {
        given(runningOrderService.runningItems(RunningOrderService.KIND_ALL, 200)).willReturn(List.of());

        RunningEquitySampler.SampleTick tick = sampler.sampleNow();

        assertThat(tick.written()).isZero();
        assertThat(tick.tsMs()).isPositive();
        verify(runningEquityRepository, never()).insertAll(anyList());
        verify(runningEquityRepository).deleteOlderThan(anyLong());
    }

    @Test
    @DisplayName("手动同步撞上定时采样：拿不到锁立刻返回 -1，不排队也不抛")
    void sampleNowReturnsMinusOneWhenBusy() throws Exception {
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            sampler.tickLock.lock();
            try {
                held.countDown();
                release.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                sampler.tickLock.unlock();
            }
        });
        holder.start();
        assertThat(held.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        try {
            RunningEquitySampler.SampleTick tick = sampler.sampleNow();

            assertThat(tick.written()).isEqualTo(-1);
            assertThat(tick.tsMs()).isZero();
            verify(runningOrderService, never()).runningItems(any(), any(Integer.class));
        } finally {
            release.countDown();
            holder.join(2000);
        }
    }

    @Test
    @DisplayName("手动同步时上游失败：written=0，不抛给调用方")
    void sampleNowSwallowsUpstreamFailure() {
        given(runningOrderService.runningItems(any(), any(Integer.class)))
                .willThrow(new RuntimeException("upstream down"));

        RunningEquitySampler.SampleTick tick = sampler.sampleNow();

        assertThat(tick.written()).isZero();
        assertThat(tick.tsMs()).isPositive();
        verify(runningEquityRepository).deleteOlderThan(anyLong());
    }
    private static Map<String, Object> card(String kind, String key, Double invested, Double equity) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", kind);
        row.put("key", key);
        row.put("investedUsd", invested);
        row.put("equityUsd", equity);
        return row;
    }
}