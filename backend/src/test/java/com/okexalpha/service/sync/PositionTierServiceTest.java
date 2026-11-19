package com.okexalpha.service.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.okexalpha.client.OkxApiClient;
import com.okexalpha.client.OkxApiException;
import com.okexalpha.repository.InstrumentRepository;
import com.okexalpha.repository.PositionTierRepository;
import com.okexalpha.repository.PositionTierRepository.TierRow;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * PositionTierService：档位解析落库 / instId→instFamily / MMR 查询 / 单族失败不中断 / 同日幂等。
 *
 * <p>纯单元测试：client 与两个 repository 都是 mock，时钟注入，不起 Spring、不连库、不联网。</p>
 *
 * <p>用例里的 JSON 形状按 2026-11-19 实测的 /public/position-tiers 响应写：data 是「每档一行」的
 * 扁平数组（tier 为 1 起的档号），另有按旧文档画的嵌套形态 [{instFamily, tier:[{...}]}] 一并覆盖。</p>
 */
class PositionTierServiceTest {

    /** 2026-11-19 22:00 Asia/Shanghai。 */
    private static final long NOW = LocalDateTime.of(2026, 11, 19, 22, 0)
            .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String BTC_TIERS = """
            [
              {"instFamily":"BTC-USDT","instId":"","uly":"BTC-USDT","tier":"1","minSz":"0","maxSz":"1000",
               "mmr":"0.004","imr":"0.01","maxLever":"100","baseMaxLoan":"","quoteMaxLoan":"","optMgnFactor":"0"},
              {"instFamily":"BTC-USDT","instId":"","uly":"BTC-USDT","tier":"2","minSz":"1000.01","maxSz":"5000",
               "mmr":"0.005","imr":"0.015","maxLever":"66.66","baseMaxLoan":"","quoteMaxLoan":"","optMgnFactor":"0"}
            ]
            """;

    private OkxApiClient client;
    private PositionTierRepository repository;
    private InstrumentRepository instrumentRepository;
    private final AtomicLong clock = new AtomicLong(NOW);

    @BeforeEach
    void setUp() {
        client = mock(OkxApiClient.class);
        repository = mock(PositionTierRepository.class);
        instrumentRepository = mock(InstrumentRepository.class);
        when(instrumentRepository.distinctLiveSwapFamilies()).thenReturn(List.of("BTC-USDT", "DOGE-USDT"));
    }

    private PositionTierService service() {
        return new PositionTierService(client, repository, instrumentRepository, true, clock::get);
    }

    private static List<JsonNode> tiers(String json) {
        List<JsonNode> nodes = new ArrayList<>();
        MAPPER.readTree(json).forEach(nodes::add);
        return nodes;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("refresh：把上游两档解析成 TierRow 落库，返回成功 family 数 1")
    void refreshParsesAndStoresTiers() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(tiers(BTC_TIERS));

        int refreshed = service().refresh(List.of("BTC-USDT"));

        assertThat(refreshed).isEqualTo(1);
        ArgumentCaptor<List<TierRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(repository).replaceFamily(eq("BTC-USDT"), eq("SWAP"), rows.capture());
        assertThat(rows.getValue()).hasSize(2);
        assertThat(rows.getValue().get(0))
                .isEqualTo(new TierRow(1, 0d, 1000d, 0.004d, 0.01d, 100d));
        assertThat(rows.getValue().get(1))
                .isEqualTo(new TierRow(2, 1000.01d, 5000d, 0.005d, 0.015d, 66.66d));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("refresh：传入 instId 时按去掉 -SWAP 的 family 请求并落库")
    void refreshStripsSwapSuffix() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(tiers(BTC_TIERS));

        assertThat(service().refresh(List.of("BTC-USDT-SWAP"))).isEqualTo(1);
        verify(client).getPositionTiers("SWAP", "BTC-USDT");
        verify(repository).replaceFamily(eq("BTC-USDT"), eq("SWAP"), anyList());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("refresh：兼容旧文档的嵌套形态 [{instFamily, tier:[...]}]")
    void refreshHandlesNestedTierShape() {
        when(client.getPositionTiers("SWAP", "ETH-USDT")).thenReturn(tiers("""
                [{"instFamily":"ETH-USDT","instType":"SWAP","tier":[
                  {"minSz":"0","maxSz":"500","mmr":"0.005","imr":"0.01","maxLever":"100"},
                  {"minSz":"500.01","maxSz":"2000","mmr":"0.01","imr":"0.02","maxLever":"50"}]}]
                """));

        assertThat(service().refresh(List.of("ETH-USDT"))).isEqualTo(1);
        ArgumentCaptor<List<TierRow>> rows = ArgumentCaptor.forClass(List.class);
        verify(repository).replaceFamily(eq("ETH-USDT"), eq("SWAP"), rows.capture());
        assertThat(rows.getValue()).extracting(TierRow::tierNo).containsExactly(1, 2);
        assertThat(rows.getValue().get(1).mmr()).isEqualTo(0.01d);
    }

    @Test
    @DisplayName("refresh：上游返回空档位时保留原数据，不计成功")
    void refreshKeepsExistingRowsWhenUpstreamEmpty() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(List.of());

        assertThat(service().refresh(List.of("BTC-USDT"))).isZero();
        verify(repository, never()).replaceFamily(anyString(), anyString(), anyList());
    }

    @Test
    @DisplayName("refresh：单个 family 抛异常只记 warn，不中断后续 family")
    void refreshContinuesAfterFailure() {
        when(client.getPositionTiers("SWAP", "BTC-USDT"))
                .thenThrow(new OkxApiException(OkxApiException.Kind.NETWORK, null, 0, "boom", null));
        when(client.getPositionTiers("SWAP", "DOGE-USDT")).thenReturn(tiers(BTC_TIERS));

        int refreshed = service().refresh(List.of("BTC-USDT", "DOGE-USDT"));

        assertThat(refreshed).isEqualTo(1);
        verify(repository, never()).replaceFamily(eq("BTC-USDT"), anyString(), anyList());
        verify(repository).replaceFamily(eq("DOGE-USDT"), eq("SWAP"), anyList());
    }

    @Test
    @DisplayName("refresh：唯一 family 失败返回 0，不抛给调用方")
    void refreshReturnsZeroWhenOnlyFamilyFails() {
        when(client.getPositionTiers(anyString(), anyString()))
                .thenThrow(new OkxApiException(OkxApiException.Kind.UPSTREAM_ERROR, "50011", 200, "boom", null));

        assertThat(service().refresh(List.of("BTC-USDT"))).isZero();
    }

    @Test
    @DisplayName("refresh：空列表直接返回 0，不打上游也不写库")
    void refreshEmptyList() {
        assertThat(service().refresh(List.of())).isZero();
        verifyNoInteractions(client, repository);
    }

    @Test
    @DisplayName("mmrFor：BTC-USDT-SWAP + 500 张命中第二档")
    void mmrForResolvesFamilyFromInstId() {
        when(repository.findMmr("BTC-USDT", 500d)).thenReturn(OptionalDouble.of(0.005d));

        OptionalDouble mmr = service().mmrFor("BTC-USDT-SWAP", 500d);

        assertThat(mmr).isPresent();
        assertThat(mmr.getAsDouble()).isEqualTo(0.005d);
        verify(repository).findMmr("BTC-USDT", 500d);
    }

    @Test
    @DisplayName("mmrFor：不以 -SWAP 结尾的 instId 直接当 family 用")
    void mmrForKeepsNonSwapInstId() {
        when(repository.findMmr("BTC-USDT", 10d)).thenReturn(OptionalDouble.empty());

        service().mmrFor("BTC-USDT", 10d);

        verify(repository).findMmr("BTC-USDT", 10d);
    }

    @Test
    @DisplayName("mmrFor：查不到档位返回 empty（调用方自己兜默认值）")
    void mmrForEmptyWhenNoTier() {
        when(repository.findMmr(anyString(), anyDouble())).thenReturn(OptionalDouble.empty());

        assertThat(service().mmrFor("BTC-USDT-SWAP", 8_000_000d)).isEmpty();
    }

    @Test
    @DisplayName("runOnce：首轮刷新全部 live family，同日第二轮跳过（幂等）")
    void runOnceRefreshesOncePerDay() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(tiers(BTC_TIERS));
        when(client.getPositionTiers("SWAP", "DOGE-USDT")).thenReturn(tiers(BTC_TIERS));
        PositionTierService service = service();

        PositionTierService.RefreshResult first = service.runOnce(false);
        PositionTierService.RefreshResult second = service.runOnce(false);

        assertThat(first.ran()).isTrue();
        assertThat(first.refreshed()).isEqualTo(2);
        assertThat(first.requested()).isEqualTo(2);
        assertThat(second.ran()).isFalse();
        assertThat(second.skippedReason()).isEqualTo("already-ran");
        assertThat(second.refreshed()).isZero();
        verify(repository, times(2)).replaceFamily(anyString(), eq("SWAP"), anyList());
    }

    @Test
    @DisplayName("runOnce：force=true 忽略同日幂等，再刷一遍")
    void runOnceForceIgnoresSameDay() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(tiers(BTC_TIERS));
        when(client.getPositionTiers("SWAP", "DOGE-USDT")).thenReturn(tiers(BTC_TIERS));
        PositionTierService service = service();

        service.runOnce(false);
        PositionTierService.RefreshResult forced = service.runOnce(true);

        assertThat(forced.ran()).isTrue();
        assertThat(forced.refreshed()).isEqualTo(2);
        verify(repository, times(4)).replaceFamily(anyString(), eq("SWAP"), anyList());
    }

    @Test
    @DisplayName("refreshFamilies：显式 family 列表只刷这些，且不占用当日幂等位")
    void refreshFamiliesHonoursExplicitList() {
        when(client.getPositionTiers("SWAP", "BTC-USDT")).thenReturn(tiers(BTC_TIERS));
        PositionTierService service = service();

        PositionTierService.RefreshResult result = service.refreshFamilies(List.of("BTC-USDT-SWAP"));

        assertThat(result.ran()).isTrue();
        assertThat(result.refreshed()).isEqualTo(1);
        assertThat(result.requested()).isEqualTo(1);
        // 显式刷新不影响当日定时轮次的判定：runOnce 仍然会跑
        assertThat(service.runOnce(false).ran()).isTrue();
    }

    @Test
    @DisplayName("status：families / lastRefreshed / totalRows 直接来自库内聚合")
    void statusReportsPersistedTotals() {
        when(repository.countFamilies()).thenReturn(212);
        when(repository.countRows()).thenReturn(4813L);
        when(repository.lastRefreshedAll())
                .thenReturn(java.util.Optional.of(LocalDateTime.of(2026, 11, 19, 9, 25, 3)));

        PositionTierService.Status status = service().status();

        assertThat(status.families()).isEqualTo(212);
        assertThat(status.totalRows()).isEqualTo(4813L);
        assertThat(status.lastRefreshed()).isEqualTo("2026-11-19T09:25:03");
    }
}
