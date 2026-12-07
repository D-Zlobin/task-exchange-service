package com.secreate.emulator.migration.core;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class V1ConstraintsAndTypesTest extends MigrationTestBase {

    @Test
    void ownerAccountRequiresAllFieldsAndUniqueLogin() throws Exception {
        long first = insertOwnerAccount("owner-1");
        assertThat(first).isPositive();
        assertSqlState("23505", () -> insertOwnerAccount("owner-1"));
        assertSqlState("23502", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO owner_account (login, password_hash, display_name, active, created_at)"
                        + " VALUES (NULL, 'hash', 'Владелец', true, now())");
            }
        });
        assertSqlState("23502", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO owner_account (login, password_hash, display_name, active)"
                        + " VALUES ('owner-2', 'hash', 'Владелец', true)");
            }
        });
    }

    @Test
    void taskStatusIsLimitedToFiveValues() throws Exception {
        for (String status : new String[]{
                "NOT_ACCEPTED", "ACCEPTED", "REJECTED_CONTENT", "EXECUTION_SUCCEEDED", "EXECUTION_FAILED"}) {
            insertTask(status);
        }
        assertSqlState("23514", () -> insertTask("PENDING"));
        assertSqlState("23514", () -> insertTask("SUCCEEDED"));
    }

    @Test
    void taskTitleAndDescriptionLengthAreChecked() throws Exception {
        insertTask(UUID.randomUUID(), "x", "y", "NOT_ACCEPTED", 0);
        insertTask(UUID.randomUUID(), "x".repeat(255), "y".repeat(4000), "ACCEPTED", 0);

        assertSqlState("23514", () -> insertTask(UUID.randomUUID(), "", "описание", "NOT_ACCEPTED", 0));
        assertSqlState("23514", () -> insertTask(UUID.randomUUID(), "заголовок", "", "NOT_ACCEPTED", 0));
        assertSqlState("22001", () -> insertTask(UUID.randomUUID(), "x".repeat(256), "y", "NOT_ACCEPTED", 0));
        assertSqlState("22001", () -> insertTask(UUID.randomUUID(), "x", "y".repeat(4001), "NOT_ACCEPTED", 0));
    }

    @Test
    void temporaryFailureCountMustNotBeNegative() throws Exception {
        insertTask(UUID.randomUUID(), "заголовок", "описание", "NOT_ACCEPTED", 3);
        assertSqlState("23514", () -> insertTask(UUID.randomUUID(), "заголовок", "описание", "NOT_ACCEPTED", -1));
    }

    @Test
    void duplicateBusinessTaskIdIsRejected() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        insertTask(businessTaskId, "заголовок", "описание", "NOT_ACCEPTED", 0);
        assertSqlState("23505", () -> insertTask(businessTaskId, "другой", "другой", "NOT_ACCEPTED", 0));
    }

    @Test
    void operationOutcomeIsLimitedAndFailuresRequireErrorCode() throws Exception {
        long taskId = insertTask("NOT_ACCEPTED");

        for (String outcome : new String[]{"ACCEPTED", "TEMPORARY_ERROR", "PERMANENT_REJECTION"}) {
            insertOperation(taskId, UUID.randomUUID(), outcome,
                    outcome.equals("ACCEPTED") ? null : "ERROR", "NORMAL");
        }
        assertSqlState("23514", () -> insertOperation(taskId, UUID.randomUUID(), "EXECUTED", null, "NORMAL"));
        assertSqlState("23514", () -> insertOperation(taskId, UUID.randomUUID(), "TEMPORARY_ERROR", null, "NORMAL"));
        assertSqlState("23514", () -> insertOperation(taskId, UUID.randomUUID(), "PERMANENT_REJECTION", null, "NORMAL"));
    }

    @Test
    void operationPresetIsLimitedToEightFixedValues() throws Exception {
        long taskId = insertTask("NOT_ACCEPTED");
        String[] presets = {"NORMAL", "UNAVAILABLE", "THREE_TEMPORARY_FAILURES", "LOST_RESPONSE_AFTER_EXECUTION",
                "PERMANENT_CONTENT_REJECTION", "EXECUTION_FAILURE", "DELAYED_RESULT_10S", "MANUAL_RESULT_DELIVERY"};
        for (String preset : presets) {
            insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, preset);
        }
        assertSqlState("23514", () -> insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "CHAOS"));
        assertSqlState("23514", () -> insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "normal"));
    }

    @Test
    void executionOutcomeUsesSuccessFailureOnly() throws Exception {
        long successTask = insertTask("EXECUTION_SUCCEEDED");
        long successTrigger = insertOperation(successTask, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        insertExecution(successTask, successTrigger, "SUCCESS", null);

        long failedTask = insertTask("EXECUTION_FAILED");
        long failedTrigger = insertOperation(failedTask, UUID.randomUUID(), "ACCEPTED", null, "EXECUTION_FAILURE");
        insertExecution(failedTask, failedTrigger, "FAILURE", "недоступен внешний исполнитель");

        long extraTask = insertTask("ACCEPTED");
        long extraTrigger = insertOperation(extraTask, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        assertSqlState("23514", () -> insertExecution(extraTask, extraTrigger, "SUCCEEDED", null));
        assertSqlState("23514", () -> insertExecution(extraTask, extraTrigger, "FAILED", "устаревшее значение"));
    }

    @Test
    void failureRequiresReasonAndCompletionTimeOrdering() throws Exception {
        long taskId = insertTask("ACCEPTED");
        long trigger = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");

        assertSqlState("23514", () -> {
            try (var ps = db.connection().prepareStatement(
                    "INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome, failure_reason)"
                            + " VALUES (?, ?, now(), now(), 'FAILURE', NULL) RETURNING id")) {
                ps.setLong(1, taskId);
                ps.setLong(2, trigger);
                ps.executeQuery();
            }
        });

        long taskTwo = insertTask("ACCEPTED");
        long triggerTwo = insertOperation(taskTwo, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        assertSqlState("23514", () -> {
            try (var ps = db.connection().prepareStatement(
                    "INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome, failure_reason)"
                            + " VALUES (?, ?, now() + interval '1 second', now(), 'SUCCESS', NULL) RETURNING id")) {
                ps.setLong(1, taskTwo);
                ps.setLong(2, triggerTwo);
                ps.executeQuery();
            }
        });
    }

    @Test
    void uuidColumnsRejectNonUuidValues() throws Exception {
        long taskId = insertTask("NOT_ACCEPTED");
        assertSqlState("22P02", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, active_preset)"
                        + " VALUES ('not-a-uuid', " + taskId + ", now(), 'ACCEPTED', 'NORMAL')");
            }
        });
        assertSqlState("22P02", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO external_task (business_task_id, title, description, created_at, status)"
                        + " VALUES ('{}', 'заголовок', 'описание', now(), 'NOT_ACCEPTED')");
            }
        });
    }

    @Test
    void timestampColumnsAreTimestamptzAndStoreUtc() throws Exception {
        assertThat(columnDataType("external_task", "created_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("incoming_operation", "received_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("execution", "started_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("execution", "completed_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("owner_account", "created_at")).isEqualTo("timestamp with time zone");

        OffsetDateTime occurred = OffsetDateTime.of(2026, 12, 7, 12, 0, 0, 0, ZoneOffset.ofHours(3));
        UUID businessTaskId = UUID.randomUUID();
        try (var ps = db.connection().prepareStatement(
                "INSERT INTO external_task (business_task_id, title, description, created_at, status)"
                        + " VALUES (?, 'заголовок', 'описание', ?, 'NOT_ACCEPTED')")) {
            ps.setObject(1, businessTaskId);
            ps.setObject(2, occurred);
            ps.executeUpdate();
        }
        try (var ps = db.connection().prepareStatement(
                "SELECT created_at FROM external_task WHERE business_task_id = ?")) {
            ps.setObject(1, businessTaskId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getObject(1, OffsetDateTime.class))
                        .isEqualTo(occurred.withOffsetSameInstant(ZoneOffset.UTC));
            }
        }
    }

    @Test
    void payloadIsJsonbAndSyncResponseLostIsBoolean() throws Exception {
        assertThat(columnDataType("incoming_operation", "request_payload")).isEqualTo("jsonb");
        assertThat(columnDataType("incoming_operation", "sync_response_lost")).isEqualTo("boolean");

        long taskId = insertTask("ACCEPTED");
        UUID operationId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        try (var ps = db.connection().prepareStatement(
                "INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, active_preset,"
                        + " request_payload, sync_response_lost, correlation_id)"
                        + " VALUES (?, ?, now(), 'ACCEPTED', 'LOST_RESPONSE_AFTER_EXECUTION', ?::jsonb, true, ?)")) {
            ps.setObject(1, operationId);
            ps.setLong(2, taskId);
            ps.setString(3, "{\"businessTaskId\":\"%s\",\"operationId\":\"%s\"}".formatted(
                    UUID.randomUUID(), operationId));
            ps.setObject(4, correlationId);
            ps.executeUpdate();
        }
        try (var ps = db.connection().prepareStatement(
                "SELECT request_payload, sync_response_lost, correlation_id FROM incoming_operation WHERE operation_id = ?")) {
            ps.setObject(1, operationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getString(1)).contains("businessTaskId");
                assertThat(rs.getBoolean(2)).isTrue();
                assertThat(rs.getObject(3, UUID.class)).isEqualTo(correlationId);
            }
        }
    }

    private static String columnDataType(String table, String column) throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT data_type FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }
}
