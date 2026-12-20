package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.okexalpha.domain.CoinProfile;
import com.okexalpha.domain.DcaBotRow;
import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.error.NotFoundException;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.HealthLevel;
import com.okexalpha.strategy.health.HealthObjectKind;

import tools.jackson.databind.ObjectMapper;

/**
 * 人工静音（G5）的入口约束。
 *
 * <p>静音是这套设计里唯一「人能直接压住判定」的通道，所以它的每条边界都必须成立：
 * 不能永久静音（否则等于删规则）、不能静音不存在的对象（否则前端拼错字会静默写空表）、
 * 不能静音未知规则。这些都不是产品口味问题，是「静音一旦失控就再也不知道风险在哪」的安全约束。</p>
 */
class HealthPinTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HealthStateRepository stateRepository;
    private DcaBotRepository dcaBotRepository;
    private CoinProfileService coinProfileService;
    private HealthQueryService service;

    @BeforeEach
    void setUp() {
        stateRepository = mock(HealthStateRepository.class);
        dcaBotRepository = mock(DcaBotRepository.class);
        coinProfileService = mock(CoinProfileService.class);
        service = new HealthQueryService(stateRepository, mock(HealthVerdictRepository.class), dcaBotRepository,
                coinProfileService, mock(HealthRunService.class), MAPPER, 60_000L);
        // 默认「写成功一行」，与真实 UPDATE 命中既有状态行时的返回值一致
        given(stateRepository.pin(anyString(), anyString(), anyString(), any(), any())).willReturn(1);
    }

    @Test
    @DisplayName("按规则静音：写入指定的过期时间与操作者")
    void pinsOneRule() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state("POS_LIQ_PROXIMITY", HealthLevel.WATCH)));

        int pinned = service.pin("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY", 24, " operator ");

        assertThat(pinned).isEqualTo(1);
        verify(stateRepository).pin(eq(HealthObjectKind.COIN), eq("BTC-USDT-SWAP"), eq("POS_LIQ_PROXIMITY"),
                any(OffsetDateTime.class), eq("operator"));
    }

    @Test
    @DisplayName("静音整个对象：逐条规则写入")
    void pinsWholeObject() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state("POS_LIQ_PROXIMITY", HealthLevel.WATCH),
                        state("POS_STOP_PROXIMITY", HealthLevel.OK)));

        assertThat(service.pin("COIN", "BTC-USDT-SWAP", null, 12, null)).isEqualTo(2);
        verify(stateRepository).pin(eq(HealthObjectKind.COIN), eq("BTC-USDT-SWAP"), eq("POS_LIQ_PROXIMITY"),
                any(OffsetDateTime.class), eq("manual"));
    }

    @Test
    @DisplayName("静音时长必须为正：永久静音等于删掉这条规则")
    void rejectsNonPositiveHours() {
        assertThatThrownBy(() -> service.pin("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY", 0, "me"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("静音时长");
        verify(stateRepository, never()).pin(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("未知规则不写库")
    void rejectsUnknownRule() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state("POS_LIQ_PROXIMITY", HealthLevel.WATCH)));
        assertThatThrownBy(() -> service.pin("COIN", "BTC-USDT-SWAP", "NOPE_RULE", 24, "me"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的规则");
    }

    @Test
    @DisplayName("未知对象种类不写库")
    void rejectsUnknownKind() {
        assertThatThrownBy(() -> service.pin("PLANET", "BTC-USDT-SWAP", null, 24, "me"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的对象种类");
    }

    @Test
    @DisplayName("不存在的币报 404，而不是静默成功")
    void rejectsMissingCoin() {
        given(coinProfileService.latest("NOPE-USDT-SWAP")).willReturn(Optional.empty());
        given(stateRepository.forObject(HealthObjectKind.COIN, "NOPE-USDT-SWAP")).willReturn(List.of());
        assertThatThrownBy(() -> service.pin("COIN", "NOPE-USDT-SWAP", null, 24, "me"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("不存在的机器人报 404")
    void rejectsMissingBot() {
        given(dcaBotRepository.find("123")).willReturn(null);
        given(stateRepository.forObject(HealthObjectKind.BOT, "123")).willReturn(List.of());
        assertThatThrownBy(() -> service.pin("BOT", "123", null, 24, "me"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @DisplayName("组合/系统是单例，不做存在性校验")
    void portfolioNeedsNoExistenceCheck() {
        given(stateRepository.forObject(HealthObjectKind.PORTFOLIO, "ACCOUNT"))
                .willReturn(List.of(state("ACCOUNT_DRAWDOWN", HealthLevel.OK)));
        assertThat(service.pin("portfolio", "ACCOUNT", null, 24, "me")).isEqualTo(1);
    }

    @Test
    @DisplayName("取消静音把过期时间清成 null")
    void unpinClearsExpiry() {
        given(stateRepository.forObject(HealthObjectKind.COIN, "BTC-USDT-SWAP"))
                .willReturn(List.of(state("POS_LIQ_PROXIMITY", HealthLevel.WATCH)));

        assertThat(service.unpin("COIN", "BTC-USDT-SWAP", "POS_LIQ_PROXIMITY")).isEqualTo(1);
        verify(stateRepository).pin(eq(HealthObjectKind.COIN), eq("BTC-USDT-SWAP"), eq("POS_LIQ_PROXIMITY"),
                (OffsetDateTime) eq(null), (String) eq(null));
    }

    private static HealthStateRow state(String rule, String level) {
        return new HealthStateRow(HealthObjectKind.COIN, "BTC-USDT-SWAP", rule, level, level, 0, 0,
                OffsetDateTime.now(), null, null, null, null, null);
    }
}
