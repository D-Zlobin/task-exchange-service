package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Наличие и форма индексов БД эмулятора, обслуживающих журналы внешних заданий,
 * операций, исполнений, результатов, доставок и внешний аудит.
 */
class IndexesExistenceTest extends RegressionTestBase {

    @Test
    void externalTaskRegistryIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("external_task", "external_task_status_idx");
        assertIndex("external_task", "external_task_created_at_idx");
        assertIndex("external_task", "external_task_latest_result_seq_idx");
    }

    @Test
    void incomingOperationsJournalIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("incoming_operation", "incoming_operation_task_received_idx");
        assertIndex("incoming_operation", "incoming_operation_received_at_idx");
        assertIndex("incoming_operation", "incoming_operation_outcome_received_idx");
    }

    @Test
    void executionsJournalIndexExists() throws Exception {
        migrateFullChain();

        assertIndex("execution", "execution_completed_at_idx");
    }

    @Test
    void resultsJournalAndDeliveryPickerIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("result", "result_task_seq_idx");
        assertIndex("result", "result_delivery_status_idx");
        assertIndex("result", "result_created_at_idx");
        assertIndex("result", "result_scheduled_delivery_idx");
        String pickerIndex = indexDefinition(connection, "result", "result_scheduled_delivery_idx");
        assertThat(pickerIndex).contains("WHERE").contains("scheduled_delivery_at");
    }

    @Test
    void deliveryCommandsAndAttemptsIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("delivery_command", "delivery_command_created_at_idx");
        assertIndex("delivery_command", "delivery_command_owner_created_idx");
        assertIndex("delivery_attempt", "delivery_attempt_result_seq_idx");
        assertIndex("delivery_attempt", "delivery_attempt_status_started_idx");
        assertIndex("delivery_attempt", "delivery_attempt_started_at_idx");
    }

    @Test
    void externalAuditFeedIndexesExist() throws Exception {
        migrateFullChain();

        assertIndex("external_audit", "external_audit_occurred_at_idx");
        assertIndex("external_audit", "external_audit_actor_occurred_idx");
        assertIndex("external_audit", "external_audit_action_occurred_idx");
    }

    private void assertIndex(String table, String index) throws Exception {
        assertThat(indexExists(connection, table, index))
                .as("index %s on %s", index, table)
                .isTrue();
    }
}
