package com.okexalpha.service.strategy.screener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.RuntimeSettingRepository;

/**
 * 选币真实开单页面开关：yml 默认 / 页面覆盖优先级、开启口令、持久化失败不改内存、启动回读。
 */
class ScreenerRealSwitchServiceTest {

    private static final OffsetDateTime AT = OffsetDateTime.parse("2026-12-18T00:55:00+08:00");

    @Test
    @DisplayName("无覆盖时跟随 yml 默认")
    void followsConfiguredDefaultWithoutOverride() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService off = new ScreenerRealSwitchService(properties(false), repo);
        off.load();
        assertThat(off.effective()).isFalse();
        assertThat(off.source()).isEqualTo("CONFIG");
        assertThat(off.status()).containsEntry("effective", false).containsEntry("configured", false)
                .containsEntry("override", null).containsEntry("confirmPhrase", "CONFIRM-ENABLE-REAL-ORDER");

        ScreenerRealSwitchService on = new ScreenerRealSwitchService(properties(true), repo);
        on.load();
        assertThat(on.effective()).isTrue();
        assertThat(on.source()).isEqualTo("CONFIG");
    }

    @Test
    @DisplayName("页面开启必须带确认口令，口令错误不落库不生效")
    void enableRequiresConfirmPhrase() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(properties(false), repo);
        assertThatThrownBy(() -> sw.setEnabled(true, "alice", null))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("CONFIRM-ENABLE-REAL-ORDER");
        assertThatThrownBy(() -> sw.setEnabled(true, "alice", "wrong"))
                .isInstanceOf(BadRequestException.class);
        verify(repo, never()).upsert(anyString(), anyString(), anyString(), anyString());
        assertThat(sw.override()).isNull();
        assertThat(sw.effective()).isFalse();
    }

    @Test
    @DisplayName("页面开启覆盖 yml 默认：先落库再生效，状态带来源与审计")
    void enablePersistsThenOverrides() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(properties(false), repo);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(ScreenerRealSwitchService.KEY, "true", "页面手动开启真实开单", "alice", AT)));
        Map<String, Object> status = sw.setEnabled(true, " alice ", ScreenerRealSwitchService.CONFIRM_ENABLE);
        verify(repo).upsert(ScreenerRealSwitchService.KEY, "true", "页面手动开启真实开单", "alice");
        assertThat(sw.effective()).isTrue();
        assertThat(sw.override()).isTrue();
        assertThat(sw.source()).isEqualTo("PAGE");
        assertThat(status).containsEntry("effective", true).containsEntry("configured", false)
                .containsEntry("override", true).containsEntry("source", "PAGE")
                .containsEntry("updatedBy", "alice").containsEntry("updatedAt", AT.toString())
                .containsEntry("note", "页面手动开启真实开单");
    }

    @Test
    @DisplayName("页面关闭不需要口令，立即覆盖 yml 默认 true")
    void disableNeedsNoConfirm() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(properties(true), repo);
        sw.setEnabled(false, null, null);
        verify(repo).upsert(ScreenerRealSwitchService.KEY, "false", "页面手动关闭真实开单", "web");
        assertThat(sw.effective()).isFalse();
        assertThat(sw.source()).isEqualTo("PAGE");
    }

    @Test
    @DisplayName("启动加载库内覆盖值；非法值或读库失败回落默认")
    void loadRestoresPersistedOverride() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(ScreenerRealSwitchService.KEY, "true", null, "alice", AT)));
        ScreenerRealSwitchService on = new ScreenerRealSwitchService(properties(false), repo);
        on.load();
        assertThat(on.effective()).isTrue();
        assertThat(on.source()).isEqualTo("PAGE");

        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(ScreenerRealSwitchService.KEY, "maybe", null, "alice", AT)));
        ScreenerRealSwitchService bad = new ScreenerRealSwitchService(properties(true), repo);
        bad.load();
        assertThat(bad.override()).isNull();
        assertThat(bad.effective()).isTrue();

        when(repo.find(ScreenerRealSwitchService.KEY)).thenThrow(new DataAccessResourceFailureException("db down"));
        ScreenerRealSwitchService failed = new ScreenerRealSwitchService(properties(false), repo);
        failed.load();
        assertThat(failed.override()).isNull();
        assertThat(failed.effective()).isFalse();
        assertThat(failed.status()).containsKey("persistError");
    }

    @Test
    @DisplayName("持久化失败时不切换内存值")
    void persistFailureKeepsPreviousState() {
        RuntimeSettingRepository repo = mock(RuntimeSettingRepository.class);
        when(repo.find(ScreenerRealSwitchService.KEY)).thenReturn(Optional.empty());
        doThrow(new DataAccessResourceFailureException("db down"))
                .when(repo).upsert(anyString(), anyString(), anyString(), anyString());
        ScreenerRealSwitchService sw = new ScreenerRealSwitchService(properties(false), repo);
        assertThatThrownBy(() -> sw.setEnabled(true, "alice", ScreenerRealSwitchService.CONFIRM_ENABLE))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("持久化失败");
        assertThat(sw.override()).isNull();
        assertThat(sw.effective()).isFalse();
    }

    private static OkxProperties properties(boolean realEnabled) {
        OkxProperties d = OkxProperties.defaults();
        OkxProperties.Strategy st = d.strategy();
        OkxProperties.Strategy.Screener base = st.screener();
        OkxProperties.Strategy.Screener screener = new OkxProperties.Strategy.Screener(base.enabled(),
                base.intervalMs(), base.topN(), base.maxPositions(), base.capitalUsd(), base.entryRule(),
                base.ttlMs(), base.weights(), realEnabled, 7L, 0d, 2, 2, 5);
        OkxProperties.Strategy.Trading trading = new OkxProperties.Strategy.Trading(true, "REAL", null, null, null,
                0.0005d, 0.0002d, 2d, 50, 50, 0d, 100d, false,
                new OkxProperties.Strategy.Trading.DailyBatch(false, "0 30 8 * * *"));
        return new OkxProperties(d.baseUrl(), d.connectTimeoutMs(), d.readTimeoutMs(), d.userAgent(), d.retry(),
                d.rateLimit(), d.backfill(), d.sync(), d.schedule(), d.apiLog(), d.db(),
                new OkxProperties.Strategy(st.enabled(), st.shadow(), st.health(), st.backtest(), trading, screener));
    }
}
