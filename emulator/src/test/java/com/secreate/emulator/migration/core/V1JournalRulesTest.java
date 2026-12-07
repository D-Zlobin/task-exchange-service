package com.secreate.emulator.migration.core;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class V1JournalRulesTest extends MigrationTestBase {

    @Test
    void severalOperationsMayBelongToOneTask() throws Exception {
        long taskId = insertTask("NOT_ACCEPTED");

        insertOperation(taskId, UUID.randomUUID(), "TEMPORARY_ERROR", "UNAVAILABLE", "UNAVAILABLE");
        insertOperation(taskId, UUID.randomUUID(), "TEMPORARY_ERROR", "UNAVAILABLE", "UNAVAILABLE");
        insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");

        assertThat(countRows("incoming_operation")).isEqualTo(3);
        assertThat(countRows("external_task")).isEqualTo(1);
    }

    @Test
    void duplicateOperationIdIsRejected() throws Exception {
        long firstTask = insertTask("NOT_ACCEPTED");
        long secondTask = insertTask("NOT_ACCEPTED");
        UUID operationId = UUID.randomUUID();
        insertOperation(firstTask, operationId, "ACCEPTED", null, "NORMAL");

        assertSqlState("23505", () -> insertOperation(secondTask, operationId, "ACCEPTED", null, "NORMAL"));
        assertThat(countRows("incoming_operation")).isEqualTo(1);
    }

    @Test
    void secondExecutionOfSameTaskIsRejected() throws Exception {
        long taskId = insertTask("ACCEPTED");
        long trigger = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        insertExecution(taskId, trigger, "SUCCESS", null);

        long anotherOperation = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        assertSqlState("23505", () -> insertExecution(taskId, anotherOperation, "FAILURE", "повторное исполнение"));

        assertThat(countRows("execution")).isEqualTo(1);
    }

    @Test
    void executionsOfDifferentTasksAreIndependent() throws Exception {
        long taskOne = insertTask("EXECUTION_SUCCEEDED");
        long triggerOne = insertOperation(taskOne, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        insertExecution(taskOne, triggerOne, "SUCCESS", null);

        long taskTwo = insertTask("EXECUTION_FAILED");
        long triggerTwo = insertOperation(taskTwo, UUID.randomUUID(), "ACCEPTED", null, "EXECUTION_FAILURE");
        insertExecution(taskTwo, triggerTwo, "FAILURE", "внешнее исполнение неудачно");

        assertThat(countRows("execution")).isEqualTo(2);
    }

    @Test
    void operationMustReferenceExistingTask() {
        assertSqlState("23503", () -> insertOperation(999_999, UUID.randomUUID(),
                "ACCEPTED", null, "NORMAL"));
    }

    @Test
    void executionMustReferenceExistingTaskAndTriggerOperation() throws Exception {
        long taskId = insertTask("ACCEPTED");
        long trigger = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");

        assertSqlState("23503", () -> insertExecution(999_999, trigger, "SUCCESS", null));
        assertSqlState("23503", () -> insertExecution(taskId, 999_999, "SUCCESS", null));
        assertThat(countRows("execution")).isZero();
    }

    @Test
    void taskDeletionIsBlockedByOperationAndExecutionReferences() throws Exception {
        long taskId = insertTask("ACCEPTED");
        insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        long trigger = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        insertExecution(taskId, trigger, "SUCCESS", null);

        assertSqlState("23503", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("DELETE FROM external_task WHERE id = " + taskId);
            }
        });
    }
}
