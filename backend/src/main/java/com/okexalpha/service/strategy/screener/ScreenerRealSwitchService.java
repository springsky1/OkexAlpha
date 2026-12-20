package com.okexalpha.service.strategy.screener;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.RuntimeSettingRepository;

import jakarta.annotation.PostConstruct;

/**
 * 选币筛选「真实开单」运行期开关（页面手动开启/关闭）。
 *
 * <p>优先级：页面写入的覆盖值（okx_runtime_setting.setting_key='screener.real-enabled'）高于 yml 的
 * {@code okx.strategy.screener.real-enabled}。开启必须带确认口令；关闭立即生效并阻止后续新开单，
 * 但不会停止已创建的机器人。开关只决定「是否允许真实开单」，实盘门禁、每日额度、存活上限、去重检查
 * 仍由 {@link ScreenerRealOrderService} 逐笔校验，不会因此绕过。</p>
 */
@Service
public class ScreenerRealSwitchService {
    private static final Logger log = LoggerFactory.getLogger(ScreenerRealSwitchService.class);

    public static final String KEY = "screener.real-enabled";
    public static final String CONFIRM_ENABLE = "CONFIRM-ENABLE-REAL-ORDER";

    private final OkxProperties properties;
    private final RuntimeSettingRepository repository;
    private volatile Boolean override;

    public ScreenerRealSwitchService(OkxProperties properties, RuntimeSettingRepository repository) {
        this.properties = properties;
        this.repository = repository;
    }

    @PostConstruct
    public void load() {
        try {
            Optional<RuntimeSettingRepository.Setting> setting = repository.find(KEY);
            if (setting.isEmpty()) {
                override = null;
                return;
            }
            Boolean value = parse(setting.get().value());
            if (value == null) {
                override = null;
                log.warn("选币真实开单开关库内值无法解析（{}），回落 yml 默认 {}", setting.get().value(), configured());
                return;
            }
            override = value;
            log.info("选币真实开单开关启动加载：override={}（yml 默认 {}，更新人 {}）", value, configured(),
                    setting.get().updatedBy());
        } catch (DataAccessException ex) {
            override = null;
            log.warn("选币真实开单开关读取失败，回落 yml 默认 {}：{}", configured(), ex.getMessage());
        }
    }

    /** yml 配置的默认值。 */
    public boolean configured() {
        OkxProperties.Strategy strategy = properties == null ? null : properties.strategy();
        OkxProperties.Strategy.Screener cfg = strategy == null ? null : strategy.screener();
        return cfg != null && cfg.realEnabled();
    }

    /** 生效值：页面覆盖优先，否则回落配置默认。 */
    public boolean effective(boolean configuredDefault) {
        Boolean value = override;
        return value != null ? value : configuredDefault;
    }

    public boolean effective() {
        return effective(configured());
    }

    public Boolean override() {
        return override;
    }

    /** CONFIG = 跟随 yml 默认；PAGE = 页面手动覆盖。 */
    public String source() {
        return override == null ? "CONFIG" : "PAGE";
    }

    /** 开关状态与最近修改审计（updatedAt/updatedBy/note），供页面展示。 */
    public Map<String, Object> status() {
        boolean configured = configured();
        boolean effective = effective(configured);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("effective", effective);
        out.put("configured", configured);
        out.put("override", override);
        out.put("source", source());
        out.put("confirmPhrase", CONFIRM_ENABLE);
        try {
            repository.find(KEY).ifPresent(setting -> {
                out.put("updatedAt", setting.updatedAt() == null ? null : setting.updatedAt().toString());
                out.put("updatedBy", setting.updatedBy());
                out.put("note", setting.note());
            });
        } catch (DataAccessException ex) {
            out.put("persistError", ex.getMessage());
        }
        return out;
    }

    /**
     * 切换开关：先持久化成功，再更新内存值；持久化失败抛 {@link IllegalStateException} 且内存不变。
     * 开启必须带 confirm={@value #CONFIRM_ENABLE}；关闭不需要口令。
     */
    public Map<String, Object> setEnabled(boolean enabled, String actor, String confirm) {
        if (enabled && !CONFIRM_ENABLE.equals(confirm)) {
            throw new BadRequestException("开启真实开单需要二次确认：confirm=" + CONFIRM_ENABLE);
        }
        boolean before = effective();
        String who = actor == null || actor.isBlank() ? "web" : actor.trim();
        String note = enabled ? "页面手动开启真实开单" : "页面手动关闭真实开单";
        try {
            repository.upsert(KEY, String.valueOf(enabled), note, who);
        } catch (DataAccessException ex) {
            throw new IllegalStateException("真实开单开关持久化失败，未切换：" + ex.getMessage(), ex);
        }
        override = enabled;
        log.info("选币真实开单开关切换：{} -> {}（操作人 {}）", before, enabled, who);
        return status();
    }

    private static Boolean parse(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s)) {
            return Boolean.TRUE;
        }
        if ("false".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }
}
