package com.secreate.backend.migration.regression;

import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Чистое применение полной цепочки V1–V7 к пустой PostgreSQL 16: версии
 * накатываются по порядку, успешно и только один раз. V7 (WP-07-01) добавляет
 * seed нагрузочных демонстрационных пользователей, новых таблиц не вводит.
 */
class FullChainCleanApplyTest extends RegressionTestBase {

    @Test
    void fullChainAppliesSevenMigrationsInOrder() {
        MigrateResult result = migrateFullChain();

        assertThat(result.migrationsExecuted).isEqualTo(7);
        assertThat(result.migrations.stream().map(m -> m.version)).containsExactly("1", "2", "3", "4", "5", "6", "7");
    }

    @Test
    void allMigrationsAreAppliedAndPendingIsEmpty() {
        migrateFullChain();

        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).hasSize(7);
        assertThat(Stream.of(applied).map(i -> i.getVersion().getVersion())).containsExactly("1", "2", "3", "4", "5", "6", "7");
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void allContractTablesFromFourGroupsExist() throws Exception {
        migrateFullChain();

        List<String> expectedTables = List.of(
                // V1 (WP-01-01)
                "users", "tasks", "creation_keys",
                // V2 (WP-01-03)
                "delivery_queue", "manual_closures", "delivery_operations", "received_results",
                "reconciliation_runs", "reconciliation_cursor", "reconciliation_findings",
                // V3 (WP-01-04)
                "inbound_errors", "inbound_error_attempts", "action_keys", "task_history",
                // V4 (WP-02-01)
                "user_sessions");
        for (String table : expectedTables) {
            assertThat(tableExists(connection, table)).as("table %s", table).isTrue();
        }
    }

    @Test
    void laterMigrationExtendsTasksWithLatestResultPointer() throws Exception {
        migrateFullChain();

        assertThat(columnExists(connection, "tasks", "latest_received_result_id")).isTrue();
        assertThat(columnExists(connection, "tasks", "business_task_id")).isTrue();
        assertThat(columnExists(connection, "tasks", "origin_business_task_id")).isTrue();
    }

    @Test
    void v5AddsPendingManualRetryTriggerToDeliveryQueue() throws Exception {
        migrateFullChain();

        // V5 (WP-03-10): сохранённый ручной триггер следующей физической отправки.
        assertThat(columnExists(connection, "delivery_queue", "pending_trigger")).isTrue();
        assertThat(columnExists(connection, "delivery_queue", "pending_operator_id")).isTrue();
    }
}
