package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class V2DeliveryRulesTest extends ResultsMigrationTestBase {

    @Test
    void repeatedResultIdInNewCommandCreatesSeparateAttemptWithoutRewritingResult() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{\"value\":1}", null, null);

        long firstCommand = insertDeliveryCommand("MANUAL",
                "[%s]".formatted(quote(result.resultId())), ownerId, "NORMAL");
        insertDeliveryAttempt(firstCommand, 0, result.seq(), "SUCCESS");

        long secondCommand = insertDeliveryCommand("MANUAL",
                "[%s]".formatted(quote(result.resultId())), ownerId, "NORMAL");
        insertDeliveryAttempt(secondCommand, 0, result.seq(), "SUCCESS");

        assertThat(countRows("delivery_attempt")).isEqualTo(2);
        assertThat(countRows("result")).isEqualTo(1);
        try (var ps = db.connection().prepareStatement(
                "SELECT delivery_status, payload = '{\"value\":1}'::jsonb FROM result WHERE seq = ?")) {
            ps.setLong(1, result.seq());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getString(1)).isEqualTo("DELIVERED");
                assertThat(rs.getBoolean(2)).isTrue();
            }
        }
    }

    @Test
    void duplicateResultIdWithinOneCommandIsAllowedAtDifferentPositions() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult first = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        InsertedResult second = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);

        long commandId = insertDeliveryCommand("MANUAL", "[%s, %s, %s]".formatted(
                quote(second.resultId()), quote(first.resultId()), quote(second.resultId())),
                ownerId, "MANUAL_RESULT_DELIVERY");
        insertDeliveryAttempt(commandId, 0, second.seq(), "SUCCESS");
        insertDeliveryAttempt(commandId, 1, first.seq(), "SUCCESS");
        insertDeliveryAttempt(commandId, 2, second.seq(), "SUCCESS");

        assertThat(countRows("delivery_attempt")).isEqualTo(3);
        assertSqlState("23505", () -> insertDeliveryAttempt(commandId, 1, first.seq(), "SUCCESS"));
    }

    @Test
    void automaticCommandsDoNotRequireOwnerAndManualOnesDo() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, null);

        insertDeliveryCommand("AUTOMATIC", "[%s]".formatted(quote(result.resultId())), null, "NORMAL");
        assertSqlState("23514", () -> insertDeliveryCommand("MANUAL", "[]", null, "NORMAL"));
        assertSqlState("23514", () -> insertDeliveryCommand("AUTOMATIC", "[]", ownerId, "NORMAL"));

        assertSqlState("23514", () -> insertDeliveryCommand("SCHEDULER", "[]", null, "NORMAL"));
        assertSqlState("23514", () -> insertDeliveryCommand("AUTOMATIC", "{}",
                null, "NORMAL"));
        assertSqlState("23514", () -> insertDeliveryCommand("AUTOMATIC", "[]", null, "CHAOS"));
    }

    @Test
    void arbitraryReleaseOrderIsPreservedByPositions() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult first = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, null);
        InsertedResult second = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, null);
        InsertedResult third = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY", "{}", null, null);

        long commandId = insertDeliveryCommand("MANUAL", "[%s, %s, %s]".formatted(
                quote(third.resultId()), quote(first.resultId()), quote(second.resultId())),
                ownerId, "MANUAL_RESULT_DELIVERY");
        insertDeliveryAttempt(commandId, 0, third.seq(), "SUCCESS");
        insertDeliveryAttempt(commandId, 1, first.seq(), "SUCCESS");
        insertDeliveryAttempt(commandId, 2, second.seq(), "SUCCESS");

        List<Long> deliveredOrder = new java.util.ArrayList<>();
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT result_seq FROM delivery_attempt"
                     + " WHERE delivery_command_id = " + commandId + " ORDER BY position_in_command")) {
            while (rs.next()) {
                deliveredOrder.add(rs.getLong(1));
            }
        }
        assertThat(deliveredOrder).containsExactly(third.seq(), first.seq(), second.seq());
    }

    @Test
    void attemptStatusIsSuccessOrFailureAndFailureRequiresErrorMessage() throws Exception {
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        long commandId = insertDeliveryCommand("AUTOMATIC", "[]", null, "NORMAL");

        insertDeliveryAttempt(commandId, 0, result.seq(), "SUCCESS");
        insertDeliveryAttempt(commandId, 1, result.seq(), "FAILURE", "основной backend недоступен");
        assertSqlState("23514", () -> insertDeliveryAttempt(commandId, 2, result.seq(), "FAILED"));
        assertSqlState("23514", () -> insertDeliveryAttempt(commandId, 3, result.seq(), "FAILURE"));
    }

    @Test
    void attemptForeignKeysAreEnforced() throws Exception {
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        long commandId = insertDeliveryCommand("AUTOMATIC", "[]", null, "NORMAL");

        assertSqlState("23503", () -> insertDeliveryAttempt(999_999, 0, result.seq(), "SUCCESS"));
        assertSqlState("23503", () -> insertDeliveryAttempt(commandId, 0, 999_999, "SUCCESS"));
        assertSqlState("23514", () -> insertDeliveryAttempt(commandId, -1, result.seq(), "SUCCESS"));
    }

    @Test
    void finishedAtMustNotPrecedeStartedAt() throws Exception {
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        long commandId = insertDeliveryCommand("AUTOMATIC", "[]", null, "NORMAL");

        assertSqlState("23514", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO delivery_attempt (delivery_command_id, position_in_command,"
                        + " result_seq, status, started_at, finished_at)"
                        + " VALUES (" + commandId + ", 0, " + result.seq() + ", 'SUCCESS',"
                        + " now(), now() - interval '1 second')");
            }
        });
    }

    private static String quote(UUID value) {
        return "\"%s\"".formatted(value);
    }
}
