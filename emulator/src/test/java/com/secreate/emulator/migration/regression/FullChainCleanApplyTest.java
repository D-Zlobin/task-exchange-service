package com.secreate.emulator.migration.regression;

import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Чистое применение полной цепочки V1–V4 к пустой PostgreSQL 16: версии
 * накатываются по порядку, singleton-пресет и демонстрационный владелец
 * сидируются миграциями V2 и V3, V4 расширяет ссылки внешнего аудита.
 */
class FullChainCleanApplyTest extends RegressionTestBase {

    @Test
    void fullChainAppliesFourMigrationsInOrder() {
        MigrateResult result = migrateFullChain();

        assertThat(result.migrationsExecuted).isEqualTo(4);
        assertThat(result.migrations.stream().map(m -> m.version)).containsExactly("1", "2", "3", "4");
    }

    @Test
    void allMigrationsAppliedAndPendingEmpty() {
        migrateFullChain();

        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).hasSize(4);
        assertThat(Stream.of(applied).map(i -> i.getVersion().getVersion())).containsExactly("1", "2", "3", "4");
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void allContractTablesFromBothGroupsExist() throws Exception {
        migrateFullChain();

        List<String> expectedTables = List.of(
                // V1 (WP-01-02)
                "owner_account", "external_task", "incoming_operation", "execution",
                // V2 (WP-01-05)
                "result", "delivery_command", "delivery_attempt", "scenario_state",
                "idempotency_key", "external_audit");
        for (String table : expectedTables) {
            assertThat(tableExists(connection, table)).as("table %s", table).isTrue();
        }
    }

    @Test
    void migrationSeedsSingleNormalPresetRow() throws Exception {
        migrateFullChain();

        assertThat(countRows(connection, "scenario_state")).isEqualTo(1);
        try (var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT id, active_preset FROM scenario_state")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
            assertThat(rs.getString(2)).isEqualTo("NORMAL");
            assertThat(rs.next()).isFalse();
        }
    }
}
