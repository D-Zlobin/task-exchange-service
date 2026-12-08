package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Повторное применение и валидация полной цепочки V1–V3: второй migrate ничего
 * не накатывает и не дублирует сид пресета и владельца, checksum не меняются,
 * validate проходит и после появления данных.
 */
class RepeatedMigrationValidateTest extends RegressionTestBase {

    @Test
    void secondMigrateExecutesNothingAndKeepsChecksums() throws Exception {
        migrateFullChain();
        Map<String, Integer> checksumsBefore = schemaHistoryChecksums();
        long presetRowsBefore = countRows(connection, "scenario_state");

        var result = flyway.migrate();

        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isZero();
        assertThat(schemaHistoryChecksums()).isEqualTo(checksumsBefore);
        assertThat(countRows(connection, "scenario_state")).isEqualTo(presetRowsBefore);
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void validatePassesAfterCleanApplyAndAfterDataAppears() throws Exception {
        migrateFullChain();
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();

        long taskId = insertExternalTask(connection, UUID.randomUUID(), "ACCEPTED");
        insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");

        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
        assertThat(schemaHistoryChecksums()).hasSize(3);
    }

    @Test
    void schemaHistoryRowsKeepTypeAndSuccess() throws Exception {
        migrateFullChain();

        try (var statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT version, type, success FROM flyway_schema_history ORDER BY installed_rank")) {
            for (int expectedVersion = 1; expectedVersion <= 3; expectedVersion++) {
                assertThat(rs.next()).as("row for version %s", expectedVersion).isTrue();
                assertThat(rs.getString(1)).isEqualTo(String.valueOf(expectedVersion));
                assertThat(rs.getString(2)).isEqualTo("SQL");
                assertThat(rs.getBoolean(3)).isTrue();
            }
            assertThat(rs.next()).isFalse();
        }
    }

    private Map<String, Integer> schemaHistoryChecksums() throws Exception {
        Map<String, Integer> checksums = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT version, checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checksums.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        return checksums;
    }
}
