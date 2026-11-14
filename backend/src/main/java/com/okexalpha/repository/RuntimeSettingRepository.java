package com.okexalpha.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 运行期开关（okx_runtime_setting）：页面写入、启动读回。 */
@Repository
public class RuntimeSettingRepository {

    private final JdbcTemplate jdbc;

    public RuntimeSettingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Setting> find(String key) {
        List<Setting> rows = jdbc.query(
                "SELECT setting_key, setting_value, note, updated_by, updated_at FROM okx_runtime_setting WHERE setting_key = ?",
                (rs, i) -> map(rs), key);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void upsert(String key, String value, String note, String actor) {
        jdbc.update("INSERT INTO okx_runtime_setting (setting_key, setting_value, note, updated_by, updated_at) "
                + "VALUES (?, ?, ?, ?, now()) "
                + "ON CONFLICT (setting_key) DO UPDATE SET setting_value = EXCLUDED.setting_value, "
                + "note = EXCLUDED.note, updated_by = EXCLUDED.updated_by, updated_at = now()",
                key, value, note, actor);
    }

    public int delete(String key) {
        return jdbc.update("DELETE FROM okx_runtime_setting WHERE setting_key = ?", key);
    }

    private static Setting map(ResultSet rs) throws SQLException {
        return new Setting(rs.getString("setting_key"), rs.getString("setting_value"), rs.getString("note"),
                rs.getString("updated_by"), rs.getObject("updated_at", OffsetDateTime.class));
    }

    /** 一行开关：值 + 最近一次修改的人与时间。 */
    public record Setting(String key, String value, String note, String updatedBy, OffsetDateTime updatedAt) {
    }
}
