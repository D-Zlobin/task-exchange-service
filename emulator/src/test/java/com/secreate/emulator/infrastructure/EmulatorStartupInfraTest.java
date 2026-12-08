package com.secreate.emulator.infrastructure;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class EmulatorStartupInfraTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    Flyway flyway;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    Environment environment;

    @Test
    void cleanStartAppliesFullMigrationChain() {
        List<MigrationInfo> applied = List.of(flyway.info().applied());
        assertThat(applied).extracting(info -> info.getVersion().getVersion()).containsExactly("1", "2", "3", "4");
        assertThat(applied).allMatch(info -> info.getState().isApplied());
        assertThat(flyway.info().pending()).isEmpty();
        flyway.validate();
    }

    @Test
    void repeatedMigrateAndValidateKeepSchemaAndChecksums() {
        Map<String, Integer> checksumsBefore = appliedChecksums();
        var result = flyway.migrate();
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isZero();
        flyway.validate();
        assertThat(appliedChecksums()).isEqualTo(checksumsBefore);
    }

    @Test
    void schemaContainsAllEmulatorTablesAndInitialNormalPreset() {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);
        assertThat(tables).containsExactlyInAnyOrder(
                "owner_account", "external_task", "incoming_operation", "execution", "result",
                "delivery_command", "delivery_attempt", "scenario_state", "idempotency_key",
                "external_audit", "flyway_schema_history");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM scenario_state", Long.class)).isOne();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class))
                .isEqualTo("NORMAL");
    }

    @Test
    void jdbcSmokeUsesOwnEmulatorDatabase() {
        assertThat(environment.getProperty("spring.datasource.url")).isEqualTo(POSTGRES.getJdbcUrl());
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo(POSTGRES.getUsername());
        Long id = jdbcTemplate.queryForObject(
                "INSERT INTO owner_account (login, password_hash, display_name, active, created_at)"
                        + " VALUES ('smoke', 'hash', 'Smoke', true, now()) RETURNING id",
                Long.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM owner_account WHERE id = ?", Long.class, id)).isOne();
        assertThat(jdbcTemplate.update("DELETE FROM owner_account WHERE id = ?", id)).isOne();
    }

    @Test
    void healthIsUpWhileOwnDatabaseAvailable() {
        ResponseEntity<String> health = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> readiness = restTemplate.getForEntity("/actuator/health/readiness", String.class);
        assertThat(readiness.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(readiness.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> liveness = restTemplate.getForEntity("/actuator/health/liveness", String.class);
        assertThat(liveness.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(liveness.getBody()).contains("\"status\":\"UP\"");
    }

    private Map<String, Integer> appliedChecksums() {
        return jdbcTemplate.query(
                "SELECT version, checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                rs -> {
                    Map<String, Integer> checksums = new LinkedHashMap<>();
                    while (rs.next()) {
                        checksums.put(rs.getString(1), rs.getInt(2));
                    }
                    return checksums;
                });
    }
}
