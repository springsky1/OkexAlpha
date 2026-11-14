package com.okexalpha.service.strategy.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.config.TradingModeHolder;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.RuntimeSettingRepository;

/** 交易模式三层优先级：页面覆盖 > yml 默认 > SHADOW 兜底；REAL 必须确认口令。 */
class TradingModeServiceTest {

    private OkxProperties properties;
    private RuntimeSettingRepository repository;
    private TradingModeService service;

    @BeforeEach
    void setUp() {
        TradingModeHolder.clear();
        properties = mock(OkxProperties.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        repository = mock(RuntimeSettingRepository.class);
        when(properties.strategy().trading().mode()).thenReturn("SHADOW");
        when(properties.strategy().trading().enabled()).thenReturn(false);
        service = new TradingModeService(properties, repository);
    }

    @AfterEach
    void tearDown() {
        TradingModeHolder.clear();
    }

    @Test
    @DisplayName("启动加载：有持久化覆盖值时 effective 取覆盖值")
    void loadRestoresPersistedOverride() {
        when(repository.find(TradingModeService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(TradingModeService.KEY, "real", "n", "web",
                        OffsetDateTime.parse("2026-11-14T06:00:00Z"))));

        service.load();

        assertThat(TradingModeHolder.override()).isEqualTo("REAL");
        assertThat(TradingModeHolder.effectiveOr("SHADOW")).isEqualTo("REAL");
    }

    @Test
    @DisplayName("启动加载：非法值忽略并回落 yml，不阻断启动")
    void loadIgnoresInvalidValue() {
        when(repository.find(TradingModeService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(TradingModeService.KEY, "LIVE", null, "web", null)));

        service.load();

        assertThat(TradingModeHolder.override()).isNull();
        assertThat(TradingModeHolder.effectiveOr("SHADOW")).isEqualTo("SHADOW");
    }

    @Test
    @DisplayName("启动加载：数据库不可用只回落 yml，不抛异常")
    void loadSurvivesDatabaseFailure() {
        when(repository.find(TradingModeService.KEY)).thenThrow(new DataAccessResourceFailureException("db down"));

        service.load();

        assertThat(TradingModeHolder.override()).isNull();
    }

    @Test
    @DisplayName("切到 DEMO：持久化 + 内存覆盖同时生效")
    void switchToDemoPersistsAndApplies() {
        when(repository.find(anyString())).thenReturn(Optional.empty());

        var status = service.switchTo("demo", "alice", null);

        verify(repository).upsert(TradingModeService.KEY, "DEMO", "覆盖 yml 默认 SHADOW", "alice");
        assertThat(TradingModeHolder.override()).isEqualTo("DEMO");
        assertThat(status).containsEntry("effective", "DEMO").containsEntry("source", "PAGE");
    }

    @Test
    @DisplayName("切到 REAL 缺确认口令：拒绝且不落库")
    void switchToRealRequiresConfirm() {
        assertThatThrownBy(() -> service.switchTo("REAL", "alice", "yes"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining(LiveTradingService.CONFIRM_REAL);
        verify(repository, never()).upsert(anyString(), anyString(), any(), any());
        assertThat(TradingModeHolder.override()).isNull();
    }

    @Test
    @DisplayName("切到 REAL 带正确口令：落库并生效")
    void switchToRealWithConfirm() {
        when(repository.find(anyString())).thenReturn(Optional.empty());

        service.switchTo("REAL", "alice", LiveTradingService.CONFIRM_REAL);

        verify(repository).upsert(TradingModeService.KEY, "REAL", "覆盖 yml 默认 SHADOW", "alice");
        assertThat(TradingModeHolder.override()).isEqualTo("REAL");
    }

    @Test
    @DisplayName("未知识别符：400 且不动内存")
    void switchToUnknownModeRejected() {
        assertThatThrownBy(() -> service.switchTo("LIVE", "alice", null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("SHADOW / DEMO / REAL");
        assertThat(TradingModeHolder.override()).isNull();
    }

    @Test
    @DisplayName("持久化失败：抛错且不切换（避免重启后静默回退）")
    void persistenceFailureKeepsCurrentMode() {
        doThrow(new DataAccessResourceFailureException("db down"))
                .when(repository).upsert(anyString(), anyString(), any(), any());

        assertThatThrownBy(() -> service.switchTo("DEMO", "alice", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未切换");
        assertThat(TradingModeHolder.override()).isNull();
    }

    @Test
    @DisplayName("恢复默认：删行并清空覆盖值")
    void resetFallsBackToConfig() {
        TradingModeHolder.setOverride("REAL");
        when(repository.find(anyString())).thenReturn(Optional.empty());

        var status = service.reset("alice");

        verify(repository).delete(TradingModeService.KEY);
        assertThat(TradingModeHolder.override()).isNull();
        assertThat(status).containsEntry("effective", "SHADOW").containsEntry("source", "CONFIG");
    }

    @Test
    @DisplayName("status 暴露 yml 默认、覆盖值、审计字段与 REAL 是否真正可下单")
    void statusExplainsSources() {
        TradingModeHolder.setOverride("DEMO");
        when(repository.find(TradingModeService.KEY)).thenReturn(Optional.of(
                new RuntimeSettingRepository.Setting(TradingModeService.KEY, "DEMO", "覆盖 yml 默认 SHADOW", "alice",
                        OffsetDateTime.parse("2026-11-14T06:00:00Z"))));

        var status = service.status();

        assertThat(status).containsEntry("effective", "DEMO").containsEntry("configured", "SHADOW")
                .containsEntry("override", "DEMO").containsEntry("source", "PAGE")
                .containsEntry("tradingEnabled", false).containsEntry("realReady", false)
                .containsEntry("updatedBy", "alice");
    }
}
