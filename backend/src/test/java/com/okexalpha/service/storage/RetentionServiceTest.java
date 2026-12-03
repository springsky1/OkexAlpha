package com.okexalpha.service.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.repository.BackfillJobRepository;
import com.okexalpha.repository.BacktestRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.ShadowRepository;

/**
 * 保留期服务的能力与边界。
 *
 * <p>断言的重点不是「删了几行」，而是五件事：各表用各自的窗口、删满要接着删、
 * 删不满要停、单表失败不连坐、开关关掉一行不动。这几件错了，要么删不干净（表继续涨），
 * 要么一轮跑太久（把 IO 打满），要么一张表卡住整轮全废。</p>
 *
 * <p>另外单独钉死一件事：回测批次走的是「批次数」而不是「行数」。一批回测的级联删除是
 * 几十万行（result + trade + equity 三张子表），按行批会把单事务撑爆，所以它的批上限
 * 由 batchSize/2000 推导，停止判据也必须用这个批大小。</p>
 */
class RetentionServiceTest {

    private ShadowRepository shadowRepository;
    private HealthVerdictRepository healthVerdictRepository;
    private BackfillJobRepository backfillJobRepository;
    private BacktestRepository backtestRepository;

    @BeforeEach
    void setUp() {
        shadowRepository = mock(ShadowRepository.class);
        healthVerdictRepository = mock(HealthVerdictRepository.class);
        backfillJobRepository = mock(BackfillJobRepository.class);
        backtestRepository = mock(BacktestRepository.class);
    }

    /** 默认窗口：与 application.yml 一致，五项都是 365 天。 */
    private RetentionService service(boolean enabled, int batchSize, int maxBatches) {
        return new RetentionService(shadowRepository, healthVerdictRepository, backfillJobRepository,
                backtestRepository, enabled, 365, 365, 365, 365, 365, batchSize, maxBatches);
    }

    @Test
    @DisplayName("五张表各用各的窗口，删不满即停，一轮各调一次")
    void purgesEachTableWithItsOwnWindow() {
        given(shadowRepository.purgeApiCallLog(365, 100)).willReturn(0);
        given(healthVerdictRepository.purgeOlderThan(365, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(365, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(365, 100)).willReturn(0);
        given(backtestRepository.purgeExpiredRuns(365, 1)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.skipped()).isFalse();
        assertThat(report.total()).isZero();
        verify(shadowRepository).purgeApiCallLog(365, 100);
        verify(healthVerdictRepository).purgeOlderThan(365, 100);
        verify(shadowRepository).purgePortfolioSnapshots(365, 100);
        verify(backfillJobRepository).purgeTerminalTasks(365, 100);
        verify(backtestRepository).purgeExpiredRuns(365, 1);
    }

    @Test
    @DisplayName("某张表删满一批就接着删，直到删不满为止")
    void keepsDrainingWhileBatchIsFull() {
        given(shadowRepository.purgeApiCallLog(365, 100)).willReturn(100, 100, 40);
        given(healthVerdictRepository.purgeOlderThan(365, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(365, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(365, 100)).willReturn(0);
        given(backtestRepository.purgeExpiredRuns(365, 1)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.apiCallLog()).isEqualTo(240L);
        verify(shadowRepository, times(3)).purgeApiCallLog(365, 100);
    }

    @Test
    @DisplayName("回测批次按批次数推进：批上限不是行数，不能拿行数当停手判据")
    void backtestRunUsesItsOwnBatchLimit() {
        given(shadowRepository.purgeApiCallLog(anyInt(), anyInt())).willReturn(0);
        given(healthVerdictRepository.purgeOlderThan(anyInt(), anyInt())).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(anyInt(), anyInt())).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(anyInt(), anyInt())).willReturn(0);
        given(backtestRepository.purgeExpiredRuns(365, 10)).willReturn(10, 10, 3);

        RetentionService.RetentionReport report = service(true, 20000, 40).runOnce();

        assertThat(report.backtestRun()).isEqualTo(23L);
        verify(backtestRepository, times(3)).purgeExpiredRuns(365, 10);
    }

    @Test
    @DisplayName("达到批数上限就停手，把剩下的留给下一轮，避免单轮长时间占 IO")
    void stopsAtMaxBatches() {
        given(shadowRepository.purgeApiCallLog(365, 100)).willReturn(100);
        given(healthVerdictRepository.purgeOlderThan(365, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(365, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(365, 100)).willReturn(0);
        given(backtestRepository.purgeExpiredRuns(365, 1)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 3).runOnce();

        assertThat(report.apiCallLog()).isEqualTo(300L);
        verify(shadowRepository, times(3)).purgeApiCallLog(365, 100);
    }

    @Test
    @DisplayName("一张表删失败只记日志，其余四张照常执行")
    void oneTableFailingDoesNotBlockOthers() {
        given(shadowRepository.purgeApiCallLog(anyInt(), anyInt()))
                .willThrow(new org.springframework.dao.QueryTimeoutException("lock timeout"));
        given(healthVerdictRepository.purgeOlderThan(365, 100)).willReturn(7);
        given(shadowRepository.purgePortfolioSnapshots(365, 100)).willReturn(5);
        given(backfillJobRepository.purgeTerminalTasks(365, 100)).willReturn(3);
        // 这批大小 100 时回测批上限 = max(1, 100/2000) = 1，返回 0 才表示「这一轮没有超期批次」
        given(backtestRepository.purgeExpiredRuns(365, 1)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.apiCallLog()).isZero();
        assertThat(report.healthVerdict()).isEqualTo(7L);
        assertThat(report.portfolioSnapshot()).isEqualTo(5L);
        assertThat(report.backfillTask()).isEqualTo(3L);
        assertThat(report.backtestRun()).isZero();
    }

    @Test
    @DisplayName("开关关掉时一行都不删，并明确标记 skipped")
    void disabledSkipsEverything() {
        RetentionService.RetentionReport report = service(false, 100, 40).runOnce();

        assertThat(report.skipped()).isTrue();
        verify(shadowRepository, never()).purgeApiCallLog(anyInt(), anyInt());
        verify(healthVerdictRepository, never()).purgeOlderThan(anyInt(), anyInt());
        verify(shadowRepository, never()).purgePortfolioSnapshots(anyInt(), anyInt());
        verify(backfillJobRepository, never()).purgeTerminalTasks(anyInt(), anyInt());
        verify(backtestRepository, never()).purgeExpiredRuns(anyInt(), anyInt());
    }
}
