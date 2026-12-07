package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Однократность бизнес-исполнения эмулятора на уровне БД: не более одной
 * записи execution на задание, уникальный operation_id каждой входящей операции,
 * несколько операций могут относиться к одному заданию.
 */
class SingleExecutionPerTaskTest extends RegressionTestBase {

    @Test
    void secondExecutionOfSameTaskIsRejected() throws Exception {
        migrateFullChain();
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "EXECUTION_SUCCEEDED");
        long firstOperation = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        insertExecution(connection, taskId, firstOperation, "SUCCESS");

        long retryOperation = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertExecution(connection, taskId, retryOperation, "SUCCESS"));

        assertThat(countRows(connection, "execution")).isEqualTo(1);
    }

    @Test
    void executionSurvivesRepeatedDeliveriesOfSameTask() throws Exception {
        migrateFullChain();
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertExternalTask(connection, businessTaskId, "EXECUTION_SUCCEEDED");

        insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        insertIncomingOperation(connection, taskId, UUID.randomUUID(), "TEMPORARY_ERROR", "TEMPORARILY_UNAVAILABLE");

        assertThat(countRows(connection, "incoming_operation")).isEqualTo(3);
        // Повторная доставка того же business_task_id не создаёт второе задание.
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                () -> insertExternalTask(connection, businessTaskId, "NOT_ACCEPTED"));
        assertThat(countRows(connection, "external_task")).isEqualTo(1);
    }

    @Test
    void everyOperationIdIsStoredExactlyOnce() throws Exception {
        migrateFullChain();
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "ACCEPTED");
        UUID operationId = UUID.randomUUID();

        insertIncomingOperation(connection, taskId, operationId, "ACCEPTED");

        expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                () -> insertIncomingOperation(connection, taskId, operationId, "ACCEPTED"));
        assertThat(countRows(connection, "incoming_operation")).isEqualTo(1);
    }

    @Test
    void operationsAndExecutionsReferenceExistingTasks() throws Exception {
        migrateFullChain();

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertIncomingOperation(connection, 999_999, UUID.randomUUID(), "ACCEPTED"));
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "ACCEPTED");
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertExecution(connection, taskId, 999_999, "SUCCESS"));
    }
}
