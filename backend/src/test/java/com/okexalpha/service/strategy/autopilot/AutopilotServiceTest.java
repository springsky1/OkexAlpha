package com.okexalpha.service.strategy.autopilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.ZonedDateTime;

import org.junit.jupiter.api.Test;

import com.okexalpha.error.BadRequestException;
import com.okexalpha.repository.AutopilotRepository;
import com.okexalpha.strategy.engine.ParamRanges;
import com.okexalpha.strategy.engine.StrategyParams;

/** 自动寻优的纯计算部分：到期时刻与配置合并校验（不连库、不起 Spring）。 */
class AutopilotServiceTest {

    private static final AutopilotRepository.Config DEFAULTS = AutopilotRepository.Config.defaults();

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private static String iso(long ms) {
        return Instant.ofEpochMilli(ms).atZone(AutopilotService.ZONE).toLocalDateTime().toString();
    }

    // ------------------------------------------------------------ nextDueAt

    @Test
    void firstRunBeforeTodaysTimeIsTodayAtRunAt() {
        // 2026-11-18T00:00Z = 08:00 +08，runAt=09:30 还没到 → 今天
        long due = AutopilotService.nextDueAt(null, 1, "09:30", AutopilotService.ZONE, ms("2026-11-18T00:00:00Z"));

        assertThat(iso(due)).isEqualTo("2026-11-18T09:30");
    }

    @Test
    void firstRunAfterTodaysTimeMovesToTomorrow() {
        // 2026-11-18T04:00Z = 12:00 +08，09:30 已过 → 明天
        long due = AutopilotService.nextDueAt(null, 1, "09:30", AutopilotService.ZONE, ms("2026-11-18T04:00:00Z"));

        assertThat(iso(due)).isEqualTo("2026-11-19T09:30");
    }

    @Test
    void firstRunExactlyAtRunAtMovesToTomorrowBecauseDueIsStrictlyAfterNow() {
        long now = ms("2026-11-18T01:30:00Z"); // 09:30 +08

        long due = AutopilotService.nextDueAt(null, 1, "09:30", AutopilotService.ZONE, now);

        assertThat(due).isGreaterThan(now);
        assertThat(iso(due)).isEqualTo("2026-11-19T09:30");
    }

    @Test
    void intervalDaysIsCountedFromLastTerminalRunLocalDate() {
        long last = ms("2026-11-18T01:30:00Z"); // 2026-11-18 09:30 +08

        // 间隔 3 天 → 2026-11-21 09:30
        assertThat(iso(AutopilotService.nextDueAt(last, 3, "09:30", AutopilotService.ZONE, nowAfterLast()))).isEqualTo("2026-11-21T09:30");
    }

    @Test
    void overdueScheduleReturnsPastInstantSoSchedulerFiresImmediately() {
        long last = ms("2026-11-18T01:30:00Z");
        long now = ms("2026-11-25T00:00:00Z"); // 一周后

        long due = AutopilotService.nextDueAt(last, 1, "09:30", AutopilotService.ZONE, now);

        assertThat(due).isLessThan(now);
    }

    @Test
    void intervalDaysBelowOneIsClampedToDaily() {
        long last = ms("2026-11-18T01:30:00Z");

        long due = AutopilotService.nextDueAt(last, 0, "09:30", AutopilotService.ZONE, nowAfterLast());

        assertThat(iso(due)).isEqualTo("2026-11-19T09:30");
    }

    private static long nowAfterLast() {
        return ms("2026-11-18T05:00:00Z");
    }

    // ------------------------------------------------------------ merge

    @Test
    void emptyUpdateKeepsEveryField() {
        AutopilotRepository.Config merged = AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, null, null, null, null, null, null, null));

        assertThat(merged).isEqualTo(DEFAULTS);
    }

    @Test
    void updateAppliesOnlyGivenFields() {
        AutopilotRepository.Config merged = AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(true, 3, "07:05", "5m", 8, 900, null, false, null, 5, "tester"));

        assertThat(merged.enabled()).isTrue();
        assertThat(merged.intervalDays()).isEqualTo(3);
        assertThat(merged.runAt()).isEqualTo("07:05");
        assertThat(merged.bar()).isEqualTo("5m");
        assertThat(merged.coinLimit()).isEqualTo(8);
        assertThat(merged.combos()).isEqualTo(900);
        assertThat(merged.autoShadow()).isFalse();
        assertThat(merged.maxRealOrders()).isEqualTo(5);
        // 未给的字段保持默认
        assertThat(merged.autoPromote()).isTrue();
        assertThat(merged.autoReal()).isFalse();
    }

    @Test
    void intervalDaysOutsideRangeIsRejected() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, 0, null, null, null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("interval_days");
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, 31, null, null, null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void runAtMustBeFiveCharacter24hClock() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, "9:30", null, null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("run_at");
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, "24:00", null, null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("run_at");
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, "23:60", null, null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void barMustBeAKnownKlinePeriod() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, "7m", null, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("bar");
    }

    @Test
    void coinLimitAndCombosRespectServerLimits() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, 0, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("coin_limit");
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, 601, null, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class);
        // 与 ParamRanges.DEFAULT_EXPAND_LIMIT = 100000 对齐
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, null, 100_001, null, null, null, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("combos");
    }

    @Test
    void fullUniverseAndLargeCombosAreAccepted() {
        // 全市场 live SWAP 543 个：解除 50 上限后必须能直接提交
        AutopilotRepository.Config merged = AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, 543, 20_000, null, null, null, null, null));
        assertThat(merged.coinLimit()).isEqualTo(543);
        assertThat(merged.combos()).isEqualTo(20_000);
        assertThat(merged.maxRealOrders()).isEqualTo(DEFAULTS.maxRealOrders());
    }

    @Test
    void maxRealOrdersAboveHardGuardIsRejected() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, null, null, null, null, null, 501, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("max_real_orders");
        // 解除旧 10 笔上限：50 笔是合法配置
        assertThat(AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, null, null, null, null, null, 50, null))
                .maxRealOrders()).isEqualTo(50);
    }

    @Test
    void autoRealWithoutAutoPromoteIsRejected() {
        assertThatThrownBy(() -> AutopilotService.merge(DEFAULTS,
                new AutopilotService.ConfigUpdate(null, null, null, null, null, null, false, null, true, null, null)))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("auto_promote");
    }

    // ------------------------------------------------------------ SKIPPED 重试冷却

    @Test
    void orderTypeFlagsAndOrderTypeOfAreInverse() {
        for (String type : AutopilotService.ORDER_TYPES) {
            boolean[] flags = AutopilotService.orderTypeFlags(type);
            assertThat(AutopilotService.orderTypeOf(flags[0], flags[1])).isEqualTo(type);
        }
        assertThat(AutopilotService.orderTypeFlags(null)).containsExactly(true, false);
        assertThat(AutopilotService.orderTypeFlags("both")).containsExactly(true, true);
        assertThatThrownBy(() -> AutopilotService.orderTypeFlags("WAT"))
                .isInstanceOf(BadRequestException.class).hasMessageContaining("order_type");
    }

    @Test
    void skippedWithinCooldownBlocksRetry() {
        long now = ms("2026-11-18T02:00:00Z");
        assertThat(AutopilotService.withinSkipCooldown("SKIPPED", now - 60_000L, now)).isTrue();
        assertThat(AutopilotService.withinSkipCooldown("SKIPPED", now - AutopilotService.SKIP_RETRY_COOLDOWN_MS + 1, now))
                .isTrue();
    }

    @Test
    void skippedAfterCooldownLetsRetryProceed() {
        long now = ms("2026-11-18T02:00:00Z");
        assertThat(AutopilotService.withinSkipCooldown("SKIPPED", now - AutopilotService.SKIP_RETRY_COOLDOWN_MS, now))
                .isFalse();
    }

    @Test
    void nonSkippedOrMissingTimestampNeverBlocks() {
        long now = ms("2026-11-18T02:00:00Z");
        assertThat(AutopilotService.withinSkipCooldown("DONE", now - 1_000L, now)).isFalse();
        assertThat(AutopilotService.withinSkipCooldown("FAILED", now - 1_000L, now)).isFalse();
        assertThat(AutopilotService.withinSkipCooldown("SKIPPED", null, now)).isFalse();
        assertThat(AutopilotService.withinSkipCooldown(null, now - 1_000L, now)).isFalse();
    }

    @Test
    void defaultRangesAreLowLeverageAndShallow() {
        ParamRanges ranges = AutopilotService.defaultRanges();
        ranges.validate();
        // 3 杠杆 × 2 层数 × 6 间隔 × 2 倍数 × 5 止盈 × 7 止损 × 2 方向 = 5040
        assertThat(ranges.combos()).isEqualTo(5040);

        StrategyParams base = new StrategyParams(StrategyParams.LONG, 100d, 3, 3, 4d, 1d, 2d, 20d, 48,
                0.0005d, 0.0002d, 0.01d, 2d, 800d);
        var grid = ranges.expand(base);
        assertThat(grid).hasSize(5040);
        assertThat(grid.stream().map(StrategyParams::key).distinct().count()).isEqualTo(5040);
        // 反证内置 648 网格的结构问题：自动寻优的网格不允许出现 5 倍以上杠杆或 5 层以上加仓
        assertThat(grid).allSatisfy(p -> {
            assertThat(p.leverage()).isBetween(1, 3);
            assertThat(p.maxLayers()).isBetween(2, 3);
            assertThat(p.stopLossPct()).isBetween(8d, 20d);
        });
    }

    @Test
    void defaultsAreOffAndSafe() {
        assertThat(DEFAULTS.enabled()).isFalse();
        assertThat(DEFAULTS.autoReal()).isFalse();
        assertThat(DEFAULTS.autoPromote()).isTrue();
        assertThat(DEFAULTS.autoShadow()).isTrue();
        assertThat(ZonedDateTime.now(AutopilotService.ZONE)).isNotNull();
    }
}
