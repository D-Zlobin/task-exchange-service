package com.secreate.emulator.infrastructure;

import com.secreate.emulator.EmulatorApplication;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class EmulatorRestartTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @Test
    void restartAppliesNoNewMigrationsAndKeepsChecksums() {
        Map<String, Object> properties = Map.of(
                "EMULATOR_DB_URL", POSTGRES.getJdbcUrl(),
                "EMULATOR_DB_USERNAME", POSTGRES.getUsername(),
                "EMULATOR_DB_PASSWORD", POSTGRES.getPassword());

        Map<String, Integer> checksumsAfterFirstStart;
        ConfigurableApplicationContext first = start(properties);
        try {
            assertThat(appliedVersions(first)).containsExactly("1", "2", "3", "4");
            checksumsAfterFirstStart = appliedChecksums(first);
        } finally {
            first.close();
        }

        ConfigurableApplicationContext second = start(properties);
        try {
            assertThat(appliedVersions(second)).containsExactly("1", "2", "3", "4");
            Flyway flyway = second.getBean(Flyway.class);
            assertThat(flyway.info().pending()).isEmpty();
            var result = flyway.migrate();
            assertThat(result.success).isTrue();
            assertThat(result.migrationsExecuted).isZero();
            flyway.validate();
            assertThat(appliedChecksums(second)).isEqualTo(checksumsAfterFirstStart);
            JdbcTemplate jdbcTemplate = second.getBean(JdbcTemplate.class);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT active_preset FROM scenario_state WHERE id = 1", String.class))
                    .isEqualTo("NORMAL");
        } finally {
            second.close();
        }
    }

    private static ConfigurableApplicationContext start(Map<String, Object> properties) {
        return new SpringApplicationBuilder(EmulatorApplication.class)
                .web(WebApplicationType.NONE)
                .properties(properties)
                .run();
    }

    private static List<String> appliedVersions(ConfigurableApplicationContext context) {
        return List.of(context.getBean(Flyway.class).info().applied()).stream()
                .map(info -> info.getVersion().getVersion())
                .toList();
    }

    private static Map<String, Integer> appliedChecksums(ConfigurableApplicationContext context) {
        return context.getBean(JdbcTemplate.class).query(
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
