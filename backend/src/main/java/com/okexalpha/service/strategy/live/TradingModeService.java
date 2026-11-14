package com.okexalpha.service.strategy.live;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.okexalpha.config.OkxProperties;
import com.okexalpha.config.TradingModeHolder;
import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.RuntimeSettingRepository;

import jakarta.annotation.PostConstruct;

/**
 * 交易模式的运行期切换（页面开关）。
 *
 * <p>三层优先级：</p>
 * <ol>
 *   <li>页面写入的覆盖值（okx_runtime_setting.setting_key='trading.mode'）——重启后仍然生效；</li>
 *   <li>没有覆盖值时跟随 yml 的 {@code okx.strategy.trading.mode}；</li>
 *   <li>未知值一律按 SHADOW 处理（门禁里 MISMATCH 会 BLOCK）。</li>
 * </ol>
 *
 * <p>切到 REAL 必须带二次确认口令（与 {@link LiveTradingService#CONFIRM_REAL} 同一个词），
 * 避免误点。切模式本身不会绕过 {@code okx.strategy.trading.enabled}：总开关仍是 false 时
 * 即使 mode=REAL 门禁依旧 BLOCK。</p>
 */
@Service
public class TradingModeService {

    private static final Logger log = LoggerFactory.getLogger(TradingModeService.class);

    public static final String KEY = "trading.mode";
    public static final Set<String> ALLOWED = Set.of(TradingModeHolder.SHADOW, TradingModeHolder.DEMO,
            TradingModeHolder.REAL);

    private final OkxProperties properties;
    private final RuntimeSettingRepository repository;

    public TradingModeService(OkxProperties properties, RuntimeSettingRepository repository) {
        this.properties = properties;
        this.repository = repository;
    }

    /** 启动时把持久化的覆盖值读回内存；读不到/非法都不阻断启动，回落 yml。 */
    @PostConstruct
    public void load() {
        try {
            Optional<RuntimeSettingRepository.Setting> setting = repository.find(KEY);
            if (setting.isEmpty()) {
                TradingModeHolder.clear();
                return;
            }
            String value = normalize(setting.get().value());
            if (ALLOWED.contains(value)) {
                TradingModeHolder.setOverride(value);
                log.info("交易模式启动加载：override={}（yml 默认 {}，更新人 {}）", value, configured(), setting.get().updatedBy());
            } else {
                TradingModeHolder.clear();
                log.warn("交易模式覆盖值非法，忽略并回落 yml：{}", setting.get().value());
            }
        } catch (DataAccessException ex) {
            TradingModeHolder.clear();
            log.warn("交易模式覆盖值读取失败，回落 yml 默认 {}：{}", configured(), ex.getMessage());
        }
    }

    public Map<String, Object> status() {
        String configured = configured();
        String override = TradingModeHolder.override();
        String effective = TradingModeHolder.effectiveOr(configured);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("effective", effective);
        out.put("configured", configured);
        out.put("override", override);
        out.put("source", override == null ? "CONFIG" : "PAGE");
        out.put("allowed", ALLOWED);
        out.put("tradingEnabled", properties.strategy().trading().enabled());
        out.put("realReady", TradingModeHolder.REAL.equals(effective) && properties.strategy().trading().enabled());
        out.put("confirmPhrase", LiveTradingService.CONFIRM_REAL);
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
     * 切换交易模式并持久化。
     *
     * @param mode    目标模式（大小写不敏感）
     * @param actor   操作人（写进审计列，缺省 "web"）
     * @param confirm 切到 REAL 时的确认口令
     */
    public Map<String, Object> switchTo(String mode, String actor, String confirm) {
        String target = normalize(mode);
        if (!ALLOWED.contains(target)) {
            throw new BadRequestException("mode 必须是 SHADOW / DEMO / REAL，收到：" + mode);
        }
        if (TradingModeHolder.REAL.equals(target) && !LiveTradingService.CONFIRM_REAL.equals(confirm)) {
            throw new BadRequestException("切到 REAL 需要二次确认：confirm=" + LiveTradingService.CONFIRM_REAL);
        }
        String who = actor == null || actor.isBlank() ? "web" : actor.trim();
        String note = (target.equals(configured()) ? "与 yml 默认相同" : "覆盖 yml 默认 " + configured());
        try {
            repository.upsert(KEY, target, note, who);
        } catch (DataAccessException ex) {
            throw new IllegalStateException("交易模式持久化失败，未切换：" + ex.getMessage(), ex);
        }
        TradingModeHolder.setOverride(target);
        log.info("交易模式切换：{} -> {}（操作人 {}）", configured(), target, who);
        return status();
    }

    /** 删除覆盖值，回到 yml 默认（页面「恢复默认」）。 */
    public Map<String, Object> reset(String actor) {
        String who = actor == null || actor.isBlank() ? "web" : actor.trim();
        try {
            repository.delete(KEY);
        } catch (DataAccessException ex) {
            throw new IllegalStateException("交易模式覆盖值删除失败，未重置：" + ex.getMessage(), ex);
        }
        TradingModeHolder.clear();
        log.info("交易模式恢复 yml 默认：{}（操作人 {}）", configured(), who);
        return status();
    }

    /** yml 默认模式。 */
    public String configured() {
        return normalize(properties.strategy().trading().mode());
    }

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return TradingModeHolder.SHADOW;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }
}
