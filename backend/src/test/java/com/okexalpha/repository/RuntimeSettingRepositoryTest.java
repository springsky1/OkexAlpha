package com.okexalpha.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** 运行期开关表的读写：UPSERT 语义与「没有行 = 跟随 yml」的读取口径。 */
class RuntimeSettingRepositoryTest {

    private JdbcTemplate jdbc;
    private RuntimeSettingRepository repository;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        repository = new RuntimeSettingRepository(jdbc);
    }

    @Test
    @DisplayName("upsert 用 ON CONFLICT 覆盖，参数顺序 key/value/note/actor")
    void upsertOverridesExistingRow() {
        repository.upsert("trading.mode", "REAL", "覆盖 yml 默认 SHADOW", "web");

        verify(jdbc).update(org.mockito.ArgumentMatchers.<String>argThat(sql -> sql.contains("ON CONFLICT (setting_key)")
                && sql.contains("DO UPDATE SET setting_value = EXCLUDED.setting_value")),
                eq("trading.mode"), eq("REAL"), eq("覆盖 yml 默认 SHADOW"), eq("web"));
    }

    @Test
    @DisplayName("find 无行时返回 empty（调用方据此回落 yml）")
    void findReturnsEmptyWhenNoRow() {
        when(jdbc.query(anyString(), any(RowMapper.class), eq("trading.mode"))).thenReturn(List.of());

        assertThat(repository.find("trading.mode")).isEmpty();
    }

    @Test
    @DisplayName("delete 按 key 删除，返回影响行数")
    void deleteReturnsAffectedRows() {
        when(jdbc.update(anyString(), eq("trading.mode"))).thenReturn(1);

        assertThat(repository.delete("trading.mode")).isEqualTo(1);
        verify(jdbc).update(org.mockito.ArgumentMatchers.<String>argThat(sql -> sql.startsWith("DELETE FROM okx_runtime_setting")),
                eq("trading.mode"));
    }

    @Test
    @DisplayName("Setting 记录保留修改人与时间，供页面展示审计信息")
    void settingCarriesAuditFields() {
        OffsetDateTime at = OffsetDateTime.parse("2026-11-14T06:30:00Z");
        RuntimeSettingRepository.Setting setting = new RuntimeSettingRepository.Setting("trading.mode", "DEMO", "n", "ops", at);

        assertThat(setting.value()).isEqualTo("DEMO");
        assertThat(setting.updatedBy()).isEqualTo("ops");
        assertThat(setting.updatedAt()).isEqualTo(at);
    }
}
