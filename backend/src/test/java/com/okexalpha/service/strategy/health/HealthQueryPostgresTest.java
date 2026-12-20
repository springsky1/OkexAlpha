package com.okexalpha.service.strategy.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import com.okexalpha.domain.HealthStateRow;
import com.okexalpha.repository.DcaBotRepository;
import com.okexalpha.repository.HealthStateRepository;
import com.okexalpha.repository.HealthVerdictRepository;
import com.okexalpha.service.strategy.health.HealthQueryService.ObjectView;
import com.okexalpha.strategy.health.CoinProfileService;
import com.okexalpha.strategy.health.HealthRules;

import tools.jackson.databind.ObjectMapper;

/** 仅适用于本机隔离测试集群（测试角色 health_test）；未指定端口时绝不使用应用数据源。 */
@EnabledIfEnvironmentVariable(named = "OKEX_HEALTH_TEST_PG_PORT", matches = "[1-9][0-9]{3,4}")
class HealthQueryPostgresTest {

    private static Connection openDatabase() throws Exception {
        int port = Integer.parseInt(System.getenv("OKEX_HEALTH_TEST_PG_PORT"));
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/okex_health_test";
        return DriverManager.getConnection(url, "health_test", "");
    }

    @Test
    void groupsAllRulesInOneQueryWithinStrictWindow() throws Exception {
        try (Connection db = openDatabase()) {
            // 同一事务固定 now()；临时表只在此连接可见，回滚时一并移除。
            db.setAutoCommit(false);
            JdbcTemplate setup = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            setup.execute("SET LOCAL search_path = pg_temp");
            setup.execute("""
                    CREATE TEMP TABLE okx_health_verdict (
                        rule text NOT NULL, checked_at timestamptz NOT NULL, outcome_24h text
                    ) ON COMMIT DROP
                    """);
            setup.update("""
                    INSERT INTO okx_health_verdict (rule, checked_at, outcome_24h)
                    SELECT ?, now() - age, outcome FROM (VALUES
                      (interval '7 days' - interval '1 microsecond', 'HIT'),
                      (interval '6 days', 'HIT'), (interval '5 days', 'MISS'),
                      (interval '4 days', 'UNKNOWN'), (interval '3 days', 'N/A'),
                      (interval '1 hour', NULL),
                      (interval '7 days', 'HIT'), (interval '8 days', 'MISS')
                    ) AS samples(age, outcome)
                    """, HealthRules.POS_LIQ_PROXIMITY);
            setup.update("INSERT INTO okx_health_verdict VALUES (?, now(), 'UNKNOWN')",
                    HealthRules.POS_HOLD_TIMEOUT);

            Connection measured = spy(db);
            HealthQueryService service = service(mock(HealthStateRepository.class), measured);

            long start = System.nanoTime();
            List<Map<String, Object>> rows = service.accuracy(7);
            System.out.printf("Health accuracy query + mapping: %.2f ms%n", (System.nanoTime() - start) / 1e6);
            verify(measured).prepareStatement(anyString());
            assertThat(rows).extracting(row -> row.get("rule")).containsExactlyElementsOf(
                    service.ruleCatalog().stream().map(row -> row.get("id")).toList());
            assertThat(rows).filteredOn(row -> HealthRules.POS_LIQ_PROXIMITY.equals(row.get("rule")))
                    .singleElement().satisfies(row -> assertThat(row)
                            .containsEntry("hits", 2L).containsEntry("total", 5L).containsEntry("accuracy", 0.4d)
                            .containsEntry("misses", 1L).containsEntry("validTotal", 3L).containsEntry("validHitRate", 0.667d)
                            .containsEntry("unknownCount", 1L).containsEntry("notApplicableCount", 1L)
                            .containsEntry("pendingCount", 1L));
            assertThat(rows).filteredOn(row -> HealthRules.POS_HOLD_TIMEOUT.equals(row.get("rule")))
                    .singleElement().satisfies(row -> assertThat(row)
                            .containsEntry("total", 1L).containsEntry("accuracy", 0d)
                            .containsEntry("validTotal", 0L).containsEntry("validHitRate", null));
            assertThat(rows).filteredOn(row -> HealthRules.POS_STOP_PROXIMITY.equals(row.get("rule")))
                    .singleElement().satisfies(row -> assertThat(row)
                            .containsEntry("total", 0L).containsEntry("accuracy", null)
                            .containsEntry("validTotal", 0L).containsEntry("validHitRate", null));
            db.rollback();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void systemGroupsByKindAndIdAndLimitsHistoryPerObject() throws Exception {
        try (Connection db = openDatabase()) {
            db.setAutoCommit(false);
            JdbcTemplate setup = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            setup.execute("SET LOCAL search_path = pg_temp");
            setup.execute("""
                    CREATE TEMP TABLE okx_health_verdict (
                        id bigserial PRIMARY KEY, checked_at timestamptz DEFAULT now(), object_kind text,
                        object_id text, rule text, level text, blocking boolean, k_value double precision,
                        p_value double precision, profile_version integer, bot_params_version integer,
                        data_quality text, message text, metric jsonb, action_taken text, outcome_1h text,
                        outcome_4h text, outcome_24h text, outcome_checked_at timestamptz
                    ) ON COMMIT DROP
                    """);
            setup.execute("""
                    INSERT INTO okx_health_verdict (object_kind, object_id, rule, checked_at)
                    SELECT 'SYSTEM', 'API', 'API_ERROR_RATE', now() - n * interval '1 hour'
                    FROM generate_series(0, 12) AS n
                    """);
            setup.execute("""
                    INSERT INTO okx_health_verdict (object_kind, object_id, rule) VALUES
                    ('PORTFOLIO', 'API', 'CLUSTER_EXPOSURE'), ('SYSTEM', 'MARKET', 'MARKET_DATA_FRESH')
                    """);
            HealthStateRepository states = mock(HealthStateRepository.class);
            given(states.findByKind("PORTFOLIO")).willReturn(List.of(
                    state("PORTFOLIO", "ACCOUNT", "ACCOUNT_DRAWDOWN", "WATCH"),
                    state("PORTFOLIO", "API", "CLUSTER_EXPOSURE", "WARN")));
            given(states.findByKind("SYSTEM")).willReturn(List.of(
                    state("SYSTEM", "API", "API_ERROR_RATE", "CRITICAL"),
                    state("SYSTEM", "API", "OBJECT_COVERAGE", "OK"),
                    state("SYSTEM", "MARKET", "MARKET_DATA_FRESH", "WARN")));
            Connection measured = spy(db);
            Map<String, Object> body = service(states, measured).system();

            assertThat(body).containsKey("objects");
            List<ObjectView> objects = (List<ObjectView>) body.get("objects");
            assertThat(objects).extracting(v -> v.objectKind() + ":" + v.objectId())
                    .containsExactlyInAnyOrder("PORTFOLIO:ACCOUNT", "PORTFOLIO:API", "SYSTEM:API", "SYSTEM:MARKET");
            assertThat(objects).contains((ObjectView) body.get("portfolio"));
            assertThat(((ObjectView) body.get("system")).objectId()).isEqualTo("SYSTEM");
            assertThat(objects).filteredOn(v -> v.objectId().equals("API") && v.objectKind().equals("SYSTEM"))
                    .singleElement().satisfies(api -> {
                        assertThat(api.rules()).hasSize(2);
                        assertThat(api.worstLevel()).isEqualTo("CRITICAL");
                        assertThat(api.recentVerdicts()).hasSize(12);
                        assertThat(api.recentVerdicts().get(0)).containsEntry("id", 1L);
                        assertThat(api.recentVerdicts().get(11)).containsEntry("id", 12L);
                    });
            assertThat(objects).filteredOn(v -> v.worstLevel().equals("WARN"))
                    .hasSize(2).allSatisfy(view -> assertThat(view.recentVerdicts()).singleElement()
                            .satisfies(row -> assertThat(row).containsEntry("objectKind", view.objectKind())
                                    .containsEntry("objectId", view.objectId())));
            verify(states).findByKind("PORTFOLIO");
            verify(states).findByKind("SYSTEM");
            verifyNoMoreInteractions(states);
            verify(measured, times(2)).prepareStatement(anyString());
            db.rollback();
        }
    }

    private static HealthStateRow state(String kind, String id, String rule, String level) {
        return new HealthStateRow(kind, id, rule, level, "OK", 1, 0,
                OffsetDateTime.parse("2026-01-01T00:00:00Z"), null, null, null, "{}", null);
    }

    private static HealthQueryService service(HealthStateRepository states, Connection measured) {
        JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(measured, true));
        return new HealthQueryService(states, new HealthVerdictRepository(jdbc), mock(DcaBotRepository.class),
                mock(CoinProfileService.class), mock(HealthRunService.class), new ObjectMapper(), 60_000L);
    }
}
