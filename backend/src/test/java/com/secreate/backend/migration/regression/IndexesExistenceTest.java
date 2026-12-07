package com.secreate.backend.migration.regression;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Наличие и форма индексов, обслуживающих ожидаемые запросы основной БД:
 * очередь планировщика и реестра, хронология результатов и истории,
 * фильтры входящего реестра ошибок, журнал операций и сверка.
 */
class IndexesExistenceTest extends RegressionTestBase {

    @Test
    void queueIndexesForSchedulerAndOperatorRegistryExist() throws Exception {
        migrateFullChain();

        assertIndex("delivery_queue", "delivery_queue_exchange_state_idx");
        assertIndex("delivery_queue", "delivery_queue_next_attempt_at_idx");
        String stateIndex = indexDefinition(connection, "delivery_queue", "delivery_queue_exchange_state_idx");
        assertThat(stateIndex).contains("WHERE").contains("PENDING_SEND");
        String attemptIndex = indexDefinition(connection, "delivery_queue", "delivery_queue_next_attempt_at_idx");
        assertThat(attemptIndex).contains("WHERE").contains("next_attempt_at IS NOT NULL");
    }

    @Test
    void resultsChronologyAndDuplicateLookupIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("received_results", "received_results_result_id_idx");
        assertIndex("received_results", "received_results_task_result_occurred_idx");
        assertIndex("received_results", "received_results_received_at_idx");
        String reportIndex = indexDefinition(connection, "received_results", "received_results_received_at_idx");
        assertThat(reportIndex).contains("WHERE").contains("outcome = 'SUCCESS'");
    }

    @Test
    void inboundRegistryFilterIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("inbound_errors", "inbound_errors_status_received_at_idx");
        assertIndex("inbound_errors", "inbound_errors_error_class_idx");
        assertIndex("inbound_errors", "inbound_errors_business_task_id_idx");
        assertIndex("inbound_errors", "inbound_errors_operation_id_idx");
        assertIndex("inbound_errors", "inbound_errors_result_id_idx");
    }

    @Test
    void taskChronologyAndInitiatorRegistryIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("task_history", "task_history_task_occurred_id_idx");
        assertIndex("tasks", "tasks_initiator_created_at_idx");
        assertIndex("tasks", "tasks_title_trgm_idx");
        assertIndex("tasks", "tasks_description_trgm_idx");
        assertIndex("tasks", "tasks_origin_idx");
        String trgmIndex = indexDefinition(connection, "tasks", "tasks_title_trgm_idx");
        assertThat(trgmIndex).contains("USING gin");
    }

    @Test
    void operationsJournalAndReconciliationIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("delivery_operations", "delivery_operations_correlation_id_idx");
        assertIndex("reconciliation_runs", "reconciliation_runs_started_at_idx");
        assertIndex("reconciliation_findings", "reconciliation_findings_run_id_idx");
        assertIndex("reconciliation_findings", "reconciliation_findings_status_idx");
    }

    @Test
    void primaryAndUniqueConstraintsCoverKeyLookups() throws Exception {
        migrateFullChain();

        Map<String, String> uniqueConstraints = Map.of(
                "users", "users_login_key",
                "tasks", "tasks_pkey",
                "creation_keys", "creation_keys_pkey",
                "delivery_queue", "delivery_queue_pkey",
                "delivery_operations", "delivery_operations_task_attempt_key",
                "reconciliation_cursor", "reconciliation_cursor_pkey",
                "action_keys", "action_keys_pkey",
                "task_history", "task_history_pkey");
        for (var entry : uniqueConstraints.entrySet()) {
            assertThat(constraintExists(entry.getKey(), entry.getValue()))
                    .as("constraint %s on %s", entry.getValue(), entry.getKey())
                    .isTrue();
        }
    }

    private void assertIndex(String table, String index) throws Exception {
        assertThat(indexExists(connection, table, index))
                .as("index %s on %s", index, table)
                .isTrue();
    }

    private boolean constraintExists(String table, String constraint) throws Exception {
        try (var ps = connection.prepareStatement(
                "SELECT 1 FROM pg_constraint WHERE conname = ? AND conrelid = ?::regclass")) {
            ps.setString(1, constraint);
            ps.setString(2, table);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
