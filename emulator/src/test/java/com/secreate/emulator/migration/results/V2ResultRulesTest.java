package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class V2ResultRulesTest extends ResultsMigrationTestBase {

    @Test
    void correctedResultWithNewResultIdDoesNotChangeExecutionOrPreviousResult() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        long operationId = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        insertExecution(taskId, operationId, "SUCCESS", null);

        InsertedResult original = insertResult(taskId, operationId, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{\"value\":1}", null, null);
        InsertedResult corrected = insertResult(taskId, null, "CORRECTED", "FAILURE",
                "AUTOMATIC", "PENDING", "NORMAL", null, "исправленное сообщение", ownerId);

        assertThat(countRows("execution")).isEqualTo(1);
        assertThat(countRows("result")).isEqualTo(2);
        assertThat(corrected.seq()).isGreaterThan(original.seq());
        assertThat(corrected.resultId()).isNotEqualTo(original.resultId());

        try (var ps = db.connection().prepareStatement(
                "SELECT source, origin_operation_id, created_by_owner_account_id, payload, error_message"
                        + " FROM result WHERE seq = ?")) {
            ps.setLong(1, corrected.seq());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getString(1)).isEqualTo("CORRECTED");
                assertThat(rs.getObject(2)).isNull();
                assertThat(rs.getLong(3)).isEqualTo(ownerId);
                assertThat(rs.getString(4)).isNull();
                assertThat(rs.getString(5)).isEqualTo("исправленное сообщение");
            }
        }
        try (var ps = db.connection().prepareStatement(
                "SELECT outcome, payload = '{\"value\":1}'::jsonb, created_by_owner_account_id"
                        + " FROM result WHERE seq = ?")) {
            ps.setLong(1, original.seq());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getString(1)).isEqualTo("SUCCESS");
                assertThat(rs.getBoolean(2)).isTrue();
                assertThat(rs.getObject(3)).isNull();
            }
        }
    }

    @Test
    void resultIdIsUniqueEvenForSameTask() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        UUID resultId = UUID.randomUUID();
        insertResultWithExplicitId(taskId, resultId, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{\"a\":1}", null, null, null);
        assertSqlState("23505", () -> insertResultWithExplicitId(taskId, UUID.randomUUID(), "CORRECTED",
                "SUCCESS", "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId, resultId));
        assertSqlState("23505", () -> insertResultWithExplicitId(insertTask("ACCEPTED"),
                UUID.randomUUID(), "CORRECTED", "SUCCESS", "AUTOMATIC", "PENDING", "NORMAL",
                "{}", null, ownerId, resultId));
    }

    @Test
    void successRequiresPayloadAndFailureRequiresErrorMessage() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        insertResult(taskId, null, "CORRECTED", "SUCCESS", "MANUAL", "PENDING",
                "MANUAL_RESULT_DELIVERY", "{\"ok\":true}", null, ownerId);
        insertResult(taskId, null, "CORRECTED", "FAILURE", "MANUAL", "PENDING",
                "MANUAL_RESULT_DELIVERY", null, "ошибка исполнения", ownerId);

        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", null, null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "FAILURE",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", null, null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "FAILURE",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{\"лишний\":1}", "ошибка", ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{\"ok\":1}", "лишняя ошибка", ownerId));
    }

    @Test
    void correctedResultsForbidOriginOperationAndRequireOwnerWhileExecutionResultsForbidOwner() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        long operationId = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");

        assertSqlState("23514", () -> insertResult(taskId, operationId, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, null));
        assertSqlState("23514", () -> insertResult(taskId, operationId, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId));

        insertResult(taskId, operationId, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
    }

    @Test
    void enumColumnsAcceptOnlyContractValues() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        assertSqlState("23514", () -> insertResult(taskId, null, "OWNER_CORRECTED", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCEEDED",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "SCHEDULER", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "MANUAL", "LOST", "MANUAL_RESULT_DELIVERY", "{}", null, ownerId));
        assertSqlState("23514", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "MANUAL", "PENDING", "CHAOS", "{}", null, ownerId));

        for (String status : new String[]{"PENDING", "HELD", "DELIVERED"}) {
            insertResult(taskId, null, "CORRECTED", "SUCCESS", "MANUAL", status,
                    "MANUAL_RESULT_DELIVERY", "{}", null, ownerId);
        }
        for (String preset : new String[]{"NORMAL", "UNAVAILABLE", "THREE_TEMPORARY_FAILURES",
                "LOST_RESPONSE_AFTER_EXECUTION", "PERMANENT_CONTENT_REJECTION", "EXECUTION_FAILURE",
                "DELAYED_RESULT_10S", "MANUAL_RESULT_DELIVERY"}) {
            insertResult(taskId, null, "CORRECTED", "SUCCESS", "AUTOMATIC", "PENDING", preset, "{}", null, ownerId);
        }
    }

    @Test
    void scheduledDeliveryTimeMustNotPrecedeCreationAndIsRequiredForDelayedStatus() throws Exception {
        long taskId = insertTask("EXECUTION_SUCCEEDED");

        assertSqlState("23514", () -> insertScheduledResult(taskId, "SCHEDULED_DELAY", null));
        assertSqlState("23514", () -> insertScheduledResult(taskId, "PENDING",
                "now() - interval '1 second'"));

        insertScheduledResult(taskId, "SCHEDULED_DELAY", "now() + interval '10 seconds'");
        insertScheduledResult(taskId, "HELD", null);
        insertScheduledResult(taskId, "PENDING", null);
    }

    @Test
    void seqIsMonotonicAndUniqueAcrossResults() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult first = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        InsertedResult second = insertResult(taskId, null, "CORRECTED", "FAILURE",
                "AUTOMATIC", "PENDING", "EXECUTION_FAILURE", null, "ошибка", ownerId);
        InsertedResult third = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);

        assertThat(second.seq()).isGreaterThan(first.seq());
        assertThat(third.seq()).isGreaterThan(second.seq());
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM (SELECT seq FROM result"
                     + " GROUP BY seq HAVING count(*) > 1) duplicates")) {
            rs.next();
            assertThat(rs.getLong(1)).isZero();
        }
    }

    @Test
    void foreignKeysAreEnforced() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        long operationId = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");

        assertSqlState("23503", () -> insertResult(999_999, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId));
        assertSqlState("23503", () -> insertResult(taskId, 999_999L, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, null));
        assertSqlState("23503", () -> insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, 999_999L));
    }

    private static void insertScheduledResult(long taskId, String deliveryStatus, String scheduledAtExpression)
            throws SQLException {
        try (var statement = db.connection().createStatement()) {
            statement.execute("INSERT INTO result (result_id, task_id, source, outcome, payload, occurred_at,"
                    + " created_at, created_under_preset, delivery_mode, delivery_status, scheduled_delivery_at)"
                    + " VALUES (gen_random_uuid(), " + taskId + ", 'EXECUTION', 'SUCCESS', '{}', now(), now(),"
                    + " 'DELAYED_RESULT_10S', 'AUTOMATIC', '" + deliveryStatus + "', "
                    + (scheduledAtExpression == null ? "NULL" : scheduledAtExpression) + ")");
        }
    }

    private static void insertResultWithExplicitId(long taskId, UUID newResultId, String source, String outcome,
                                                   String deliveryMode, String deliveryStatus, String preset,
                                                   String payload, String errorMessage,
                                                   Long createdByOwnerAccountId, UUID forcedResultId)
            throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO result (result_id, task_id, source, outcome, payload, error_message, occurred_at,"
                        + " created_at, created_under_preset, delivery_mode, delivery_status, created_by_owner_account_id)"
                        + " VALUES (?, ?, ?, ?, ?::jsonb, ?, now(), now(), ?, ?, ?, ?)")) {
            ps.setObject(1, forcedResultId == null ? newResultId : forcedResultId);
            ps.setLong(2, taskId);
            ps.setString(3, source);
            ps.setString(4, outcome);
            ps.setString(5, payload);
            ps.setString(6, errorMessage);
            ps.setString(7, preset);
            ps.setString(8, deliveryMode);
            ps.setString(9, deliveryStatus);
            if (createdByOwnerAccountId == null) {
                ps.setNull(10, java.sql.Types.BIGINT);
            } else {
                ps.setLong(10, createdByOwnerAccountId);
            }
            ps.executeUpdate();
        }
    }
}
