package com.secreate.backend.infrastructure;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Чистый запуск приложения применяет всю цепочку V1–V7 к пустой PostgreSQL;
 * повторный validate/migrate не меняет схему и checksum.
 */
class FlywayMigrationApplicationTests extends InfrastructureTestBase {

    private static final List<String> KEY_TABLES = List.of(
            "users", "user_sessions", "tasks", "delivery_queue", "received_results", "inbound_errors", "task_history");

    private static final List<String> EXPECTED_SCRIPTS = List.of(
            "V1__create_users_tasks_and_creation_keys.sql",
            "V2__create_exchange_and_reconciliation.sql",
            "V3__create_history_and_inbound_errors.sql",
            "V4__seed_demo_users.sql",
            "V5__add_pending_manual_retry_trigger.sql",
            "V6__add_inbound_error_public_id.sql",
            "V7__seed_load_demo_users.sql");

    @Autowired
    Flyway flyway;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void cleanStartAppliesAllMigrationsToKeyTables() {
        List<Map<String, Object>> history = jdbcTemplate.queryForList("""
                select version, description, script, type, success, checksum
                from flyway_schema_history
                where version is not null
                order by installed_rank
                """);

        assertThat(history).hasSize(7);
        assertThat(history).extracting(row -> row.get("version")).containsExactly("1", "2", "3", "4", "5", "6", "7");
        assertThat(history).extracting(row -> row.get("script")).containsExactlyElementsOf(EXPECTED_SCRIPTS);
        assertThat(history).allSatisfy(row -> {
            assertThat(row.get("success")).isEqualTo(true);
            assertThat(row.get("type")).isEqualTo("SQL");
            assertThat(row.get("checksum")).isNotNull();
            assertThat((Integer) row.get("checksum")).isNotZero();
        });

        assertThat(publicTables()).containsAll(KEY_TABLES);
    }

    @Test
    void repeatedValidateAndMigrateChangeNothing() {
        flyway.validate();
        List<Integer> checksumsBefore = appliedChecksums();
        Set<String> tablesBefore = publicTables();

        assertThat(flyway.migrate().migrationsExecuted).isZero();

        flyway.validate();
        assertThat(appliedChecksums()).isEqualTo(checksumsBefore);
        assertThat(publicTables()).isEqualTo(tablesBefore);
    }

    @Test
    void migrationMetadataMatchesChain() {
        List<MigrationInfo> applied = List.of(flyway.info().applied());
        assertThat(applied).hasSize(7);
        assertThat(applied).allMatch(info -> info.getState().isApplied());
        assertThat(applied)
                .extracting(info -> info.getVersion().getVersion())
                .containsExactly("1", "2", "3", "4", "5", "6", "7");
    }

    private List<Integer> appliedChecksums() {
        return jdbcTemplate.queryForList("""
                select checksum from flyway_schema_history
                where version is not null
                order by installed_rank
                """, Integer.class);
    }

    private Set<String> publicTables() {
        return jdbcTemplate.queryForList("""
                select table_name from information_schema.tables
                where table_schema = 'public' and table_type = 'BASE TABLE'
                """, String.class)
                .stream()
                .collect(Collectors.toSet());
    }
}
