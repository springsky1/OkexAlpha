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
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.repository.ShadowRepository;

/**
 * 保留期服务的能力与边界。
 *
 * <p>断言的重点不是「删了几行」，而是四件事：各表用各自的窗口、删满要接着删、
 * 删不满要停、单表失败不连坐。这四件事错了，要么删不干净（表继续涨），
 * 要么一轮跑太久（把 IO 打满），要么一张表卡住整轮全废。</p>
 */
class RetentionServiceTest {

    private ShadowRepository shadowRepository;
    private HealthVerdictRepository healthVerdictRepository;
    private BackfillJobRepository backfillJobRepository;

    @BeforeEach
    void setUp() {
        shadowRepository = mock(ShadowRepository.class);
        healthVerdictRepository = mock(HealthVerdictRepository.class);
        backfillJobRepository = mock(BackfillJobRepository.class);
    }

    private RetentionService service(boolean enabled, int batchSize, int maxBatches) {
        return new RetentionService(shadowRepository, healthVerdictRepository, backfillJobRepository,
                enabled, 14, 30, 90, 30, batchSize, maxBatches);
    }

    @Test
    @DisplayName("四张表各用各的窗口，删不满即停，一轮只调四次")
    void purgesEachTableWithItsOwnWindow() {
        given(shadowRepository.purgeApiCallLog(14, 100)).willReturn(0);
        given(healthVerdictRepository.purgeOlderThan(30, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(90, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(30, 100)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.skipped()).isFalse();
        assertThat(report.total()).isZero();
        verify(shadowRepository).purgeApiCallLog(14, 100);
        verify(healthVerdictRepository).purgeOlderThan(30, 100);
        verify(shadowRepository).purgePortfolioSnapshots(90, 100);
        verify(backfillJobRepository).purgeTerminalTasks(30, 100);
    }

    @Test
    @DisplayName("某张表删满一批就接着删，直到删不满为止")
    void keepsDrainingWhileBatchIsFull() {
        given(shadowRepository.purgeApiCallLog(14, 100)).willReturn(100, 100, 40);
        given(healthVerdictRepository.purgeOlderThan(30, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(90, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(30, 100)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.apiCallLog()).isEqualTo(240L);
        verify(shadowRepository, times(3)).purgeApiCallLog(14, 100);
    }

    @Test
    @DisplayName("达到批数上限就停手，把剩下的留给下一轮，避免单轮长时间占 IO")
    void stopsAtMaxBatches() {
        given(shadowRepository.purgeApiCallLog(14, 100)).willReturn(100);
        given(healthVerdictRepository.purgeOlderThan(30, 100)).willReturn(0);
        given(shadowRepository.purgePortfolioSnapshots(90, 100)).willReturn(0);
        given(backfillJobRepository.purgeTerminalTasks(30, 100)).willReturn(0);

        RetentionService.RetentionReport report = service(true, 100, 3).runOnce();

        assertThat(report.apiCallLog()).isEqualTo(300L);
        verify(shadowRepository, times(3)).purgeApiCallLog(14, 100);
    }

    @Test
    @DisplayName("一张表删失败只记日志，其余三张照常执行")
    void oneTableFailingDoesNotBlockOthers() {
        given(shadowRepository.purgeApiCallLog(anyInt(), anyInt()))
                .willThrow(new org.springframework.dao.QueryTimeoutException("lock timeout"));
        given(healthVerdictRepository.purgeOlderThan(30, 100)).willReturn(7);
        given(shadowRepository.purgePortfolioSnapshots(90, 100)).willReturn(5);
        given(backfillJobRepository.purgeTerminalTasks(30, 100)).willReturn(3);

        RetentionService.RetentionReport report = service(true, 100, 40).runOnce();

        assertThat(report.apiCallLog()).isZero();
        assertThat(report.healthVerdict()).isEqualTo(7L);
        assertThat(report.portfolioSnapshot()).isEqualTo(5L);
        assertThat(report.backfillTask()).isEqualTo(3L);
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
    }
}
