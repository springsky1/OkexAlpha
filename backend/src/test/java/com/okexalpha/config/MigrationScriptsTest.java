package com.okexalpha.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 迁移脚本自身：存在、可读、按文件名排序、内容符合预期、校验和稳定。 */
class MigrationScriptsTest {

    private static List<Resource> migrations() throws Exception {
        Resource[] found = new PathMatchingResourcePatternResolver()
                .getResources(SchemaMigrationRunner.LOCATION_PATTERN);
        List<Resource> list = new ArrayList<>(List.of(found));
        list.sort((a, b) -> SchemaMigrationRunner.idOf(a).compareTo(SchemaMigrationRunner.idOf(b)));
        return list;
    }

    @Test
    void shipsOrderedMigrations() throws Exception {
        List<String> ids = migrations().stream().map(SchemaMigrationRunner::idOf).toList();

        assertThat(ids).containsExactly(
                "001_kline_and_funding_types",
                "002_timescale_hypertables",
                "003_timescale_compression",
                "004_timescale_integer_now_function",
                "005_kline_compression_tuning",
                "006_compress_historical_chunks",
                "007_strategy_backtest_columns",
                "008_backtest_result_keys",
                "009_credential_vault",
                "010_strategy_status_stopped",
                "011_daily_martingale",
                "012_exchange_mirror",
                "013_runtime_setting",
                "014_autopilot",
                "015_position_tier",
                "016_autopilot_preset",
                "017_health_coin_profile",
                "018_dca_bot",
                "019_health_state_release",
                "020_health_check_p_value",
                "021_health_action_log",
                "022_running_equity",
                "023_strategy_screener",
                "024_screener_schema_sync",
                "025_kline_compression_retention",
                "026_shadow_param_fingerprint",
                "027_shadow_ledger_v2",
                "028_screen_real_bot",
                "029_account_equity_snapshot", "030_autopilot_param_ranges", "031_backfill_skip_and_history",
                "032_optimizer_progress", "033_autopilot_progress_index");
    }

    @Test
    void compressionTuningMigrationChangesSegmentByAndRecompresses() throws Exception {
        String sql = text("db/migrations/005_kline_compression_tuning.sql").toLowerCase(Locale.ROOT);

        // 实测结论：segmentby 用 inst_id 会把 chunk 切成几百个极窄 segment，压缩后反而变大
        assertThat(sql).contains("compress_segmentby = ''bar,kline_type''");
        assertThat(sql).contains("compress_orderby = ''inst_id, ts_ms desc''");
        // 改设置前必须先把已压缩 chunk 全部解压
        assertThat(sql).contains("decompress_chunk");
        assertThat(sql).contains("okx_kline");
    }

    @Test
    void historicalChunkMigrationUsesShowChunksWithAbsoluteCutoff() throws Exception {
        String sql = text("db/migrations/006_compress_historical_chunks.sql").toLowerCase(Locale.ROOT);

        // bigint 时间维度的 chunks 视图 range_start/range_end 恒为 NULL，只能用 show_chunks 按毫秒筛
        assertThat(sql).contains("show_chunks('public.okx_kline', older_than => cutoff)");
        assertThat(sql).contains("okx_now_ms() - 2592000000");
        assertThat(sql).contains("is_compressed is not true"); // 幂等：已压缩的 chunk 跳过
        assertThat(sql).contains("compress_chunk");
    }

    @Test
    void compressionRetentionMigrationRestoresColumnstoreAndAddsTimeIndexes() throws Exception {
        String sql = text("db/migrations/025_kline_compression_retention.sql").toLowerCase(Locale.ROOT);

        // 压缩策略曾被 db/ops/pause-compression.sql 手工关掉再没恢复，迁移必须把它固化回来：
        // 漏了 compress = true 这一句，hypertable 仍是「定义了压缩设置但没启用」的状态。
        assertThat(sql).contains("timescaledb.compress = true");
        assertThat(sql).contains("compress_segmentby = ''bar,kline_type''");
        assertThat(sql).contains("compress_orderby = ''inst_id, ts_ms desc''");
        assertThat(sql).contains("alter_job(1000");
        assertThat(sql).contains("scheduled => true");
        // 迁移里不压历史块：98 GB 单事务会长时间持锁，积压交给运维脚本
        // （只断言没有真正的执行调用；文件头注释里提到这个函数名是允许的）
        assertThat(sql).doesNotContain("perform compress_chunk(");
        // 保留期分批删除依赖这两个时间索引
        assertThat(sql).contains("idx_okx_health_verdict_time");
        assertThat(sql).contains("idx_okx_task_finished");
    }

    @Test
    void integerNowFunctionMigrationBindsBigintDimension() throws Exception {
        String sql = text("db/migrations/004_timescale_integer_now_function.sql").toLowerCase(Locale.ROOT);

        // bigint 时间维度必须绑定 integer now 函数，否则压缩策略每天报 "integer_now function not set"
        assertThat(sql).contains("create or replace function okx_now_ms");
        assertThat(sql).contains("set_integer_now_func");
        assertThat(sql).contains("okx_kline");
        assertThat(sql).contains("okx_funding_rate");
    }

    @Test
    void typeMigrationConvertsToDoublePrecisionAndBoolean() throws Exception {
        String sql = text("db/migrations/001_kline_and_funding_types.sql").toLowerCase(Locale.ROOT);

        assertThat(sql).contains("double precision");
        assertThat(sql).contains("boolean");
        assertThat(sql).contains("okx_kline");
        assertThat(sql).contains("okx_funding_rate");
        assertThat(sql).contains("information_schema.columns");
    }

    @Test
    void hypertableMigrationIsGuardedByExtensionAvailability() throws Exception {
        String sql = text("db/migrations/002_timescale_hypertables.sql").toLowerCase(Locale.ROOT);

        assertThat(sql).contains("pg_available_extensions");
        assertThat(sql).contains("create extension if not exists timescaledb");
        assertThat(sql).contains("create_hypertable");
        assertThat(sql).contains("604800000");
        assertThat(sql).contains("drop index if exists idx_okx_kline_ts_brin");
    }

    @Test
    void compressionMigrationUsesBigintIntervalAndSegmentBy() throws Exception {
        String sql = text("db/migrations/003_timescale_compression.sql").toLowerCase(Locale.ROOT);

        assertThat(sql).contains("timescaledb.compress_segmentby");
        assertThat(sql).contains("timescaledb.compress_orderby");
        assertThat(sql).contains("add_compression_policy");
        assertThat(sql).contains("2592000000");
        assertThat(sql).contains("autovacuum_vacuum_scale_factor");
    }

    @Test
    void strategyStatusMigrationAllowsStopped() throws Exception {
        String sql = text("db/migrations/010_strategy_status_stopped.sql").toLowerCase(Locale.ROOT);

        // 订单中心的"停止"要能真正落 STOPPED，所以先丢旧约束再重建（幂等）
        assertThat(sql).contains("drop constraint if exists ck_okx_strategy_status");
        assertThat(sql).contains("add constraint ck_okx_strategy_status");
        assertThat(sql).contains("'stopped'");
        assertThat(sql).contains("okx_strategy");
    }

    @Test
    void schemaDeclaresMigrationLedger() throws Exception {
        String sql = text("db/schema.sql").toLowerCase(Locale.ROOT);

        assertThat(sql).contains("okx_schema_migration");
        assertThat(sql).contains("checksum");
        assertThat(sql).doesNotContain("idx_okx_kline_ts_brin");
    }

    @Test
    void runningEquityMigrationDeclaresAppendOnlySeries() throws Exception {
        String sql = text("db/migrations/022_running_equity.sql").toLowerCase(Locale.ROOT);

        // 幂等建表：启动时 schema.sql 与迁移都会跑，重复执行不能炸
        assertThat(sql).contains("create table if not exists okx_running_equity");
        // 采样只追加：同 (kind, key, ts) 撞键必须能 DO NOTHING，所以唯一键是这套三列
        assertThat(sql).contains("unique (item_kind, item_key, ts_ms)");
        // 曲线查询的形状是 (item_kind, item_key) + ts_ms 倒序取最近 N 条
        assertThat(sql).contains("idx_okx_running_equity_item");
        assertThat(sql).contains("(item_kind, item_key, ts_ms desc)");
    }

    @Test
    void schemaDeclaresRunningEquityTable() throws Exception {
        String sql = text("db/schema.sql").toLowerCase(Locale.ROOT);

        // schema.sql 与 022 迁移必须等价：只跑 auto-init 不跑迁移的部署也要有这张表
        assertThat(sql).contains("create table if not exists okx_running_equity");
        assertThat(sql).contains("unique (item_kind, item_key, ts_ms)");
        assertThat(sql).contains("idx_okx_running_equity_item");
    }

    @Test
    void screenerMigrationDeclaresSnapshotRowAndSignal() throws Exception {
        String sql = text("db/migrations/023_strategy_screener.sql").toLowerCase(Locale.ROOT);

        // 三段流水线各自可复盘：一轮筛选用快照，落选原因留在行表，信号有自己的生命周期
        assertThat(sql).contains("create table if not exists okx_screen_snapshot");
        assertThat(sql).contains("create table if not exists okx_screen_row");
        assertThat(sql).contains("create table if not exists okx_entry_signal");
        // 同一轮里一个币只能有一行；同一轮同一币也只能出一条信号（防重复开单）
        assertThat(sql).contains("unique (snapshot_id, inst_id)");
        assertThat(sql).contains("uq_okx_entry_signal_snapshot_inst");
        // 信号状态是受约束的有限集合，不能靠字符串约定
        assertThat(sql).contains("check (status in");
        // 快照被清理时行跟着走，但信号要留着复盘
        assertThat(sql).contains("on delete cascade");
        assertThat(sql).contains("on delete set null");
    }

    @Test
    void schemaDeclaresScreenerTables() throws Exception {
        String sql = text("db/schema.sql").toLowerCase(Locale.ROOT);

        // 只跑 auto-init 不跑迁移的部署也要有这三张表，所以 schema.sql 与 023 必须等价
        assertThat(sql).contains("create table if not exists okx_screen_snapshot");
        assertThat(sql).contains("create table if not exists okx_screen_row");
        assertThat(sql).contains("create table if not exists okx_entry_signal");
        assertThat(sql).contains("unique (snapshot_id, inst_id)");
        assertThat(sql).contains("idx_okx_entry_signal_status");
    }

    @Test
    void idStripsSqlSuffixAndChecksumMatchesContent() throws Exception {
        ClassPathResource resource = new ClassPathResource("db/migrations/001_kline_and_funding_types.sql");

        assertThat(SchemaMigrationRunner.idOf(resource)).isEqualTo("001_kline_and_funding_types");

        String checksum = SchemaMigrationRunner.checksum(resource);
        assertThat(checksum).hasSize(64).matches("[0-9a-f]{64}");
        // 同一内容必须得到同一个校验和（换机器/换 JVM 也一样）
        assertThat(SchemaMigrationRunner.checksum(new ClassPathResource("db/migrations/001_kline_and_funding_types.sql")))
                .isEqualTo(checksum);

        byte[] bytes = resource.getInputStream().readAllBytes();
        String expected = HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(checksum).isEqualTo(expected);
    }

    private static String text(String classpathLocation) throws Exception {
        return new ClassPathResource(classpathLocation).getContentAsString(StandardCharsets.UTF_8);
    }
}
