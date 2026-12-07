package com.secreate.backend.migration.exchange;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static com.secreate.backend.migration.exchange.ExchangeTestSupport.assertSqlState;

/**
 * Поведенческие проверки delivery_queue и manual_closures на реальном PostgreSQL 16:
 * 1:1 к tasks, перечисление состояний обмена и классов ошибок, неограниченный сверху
 * attempt_count, обязательность NULL next_attempt_at для MANUALLY_CLOSED и
 * единственность ручного закрытия с автором и причиной.
 */
class V2QueueTest extends ExchangeMigrationTestBase {

    @Test
    void queueEntryIsUniquePerTask() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            ExchangeTestSupport.insertQueueEntry(c, taskId, "PENDING_SEND", null, 0);

            assertSqlState("23505",
                    () -> ExchangeTestSupport.insertQueueEntry(c, taskId, "PENDING_RETRY", null, 1));
        }
    }

    @Test
    void queueTaskMustExist() throws Exception {
        try (Connection c = openConnection()) {
            assertSqlState("23503",
                    () -> ExchangeTestSupport.insertQueueEntry(c, UUID.randomUUID(), "PENDING_SEND", null, 0));
        }
    }

    @Test
    void exchangeStateIsRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            for (String state : new String[]{"PENDING_SEND", "PENDING_RETRY", "PENDING_RESULT",
                    "ACTION_REQUIRED", "MANUALLY_CLOSED", "PROCESSING_COMPLETED"}) {
                ExchangeTestSupport.insertQueueEntry(
                        c, ExchangeTestSupport.insertTask(c, initiator), state, null, 0);
            }

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertQueueEntry(
                            c, ExchangeTestSupport.insertTask(c, initiator), "DONE", null, 0));
        }
    }

    @Test
    void attemptCountHasNoSchemaUpperBound() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);

            ExchangeTestSupport.insertQueueEntry(c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_SEND", null, 0);
            ExchangeTestSupport.insertQueueEntry(c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_RETRY", null, 7);
            ExchangeTestSupport.insertQueueEntry(
                    c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_RETRY", null, 100_000);

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertQueueEntry(
                            c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_SEND", null, -1));
        }
    }

    @Test
    void manuallyClosedLeavesActiveQueue() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID openTask = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertQueueEntry(c, openTask, "MANUALLY_CLOSED",
                            ExchangeTestSupport.BASE_TIME.plusHours(1), 0));

            ExchangeTestSupport.insertQueueEntry(c, openTask, "MANUALLY_CLOSED", null, 3);
        }
    }

    @Test
    void lastErrorClassIsRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);

            ExchangeTestSupport.insertQueueEntry(
                    c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_RETRY", null, 2, "TEMPORARY");
            ExchangeTestSupport.insertQueueEntry(
                    c, ExchangeTestSupport.insertTask(c, initiator), "ACTION_REQUIRED", null, 2, "PERMANENT_CONTENT");

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertQueueEntry(
                            c, ExchangeTestSupport.insertTask(c, initiator), "PENDING_RETRY", null, 2, "UNKNOWN"));
        }
    }

    @Test
    void manualClosureKeepsFirstAuthorReasonAndTime() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, operator);

            insertManualClosure(c, taskId, "customer asked to stop", operator);

            assertSqlState("23505", () -> insertManualClosure(c, taskId, "other reason", operator));
        }
    }

    @Test
    void manualClosureRequiresReasonAuthorAndExistingTask() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, operator);

            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                                + "VALUES (?, NULL, 'x', ?, ?)")) {
                    ps.setObject(1, taskId);
                    ps.setObject(2, operator);
                    ps.setObject(3, ExchangeTestSupport.BASE_TIME);
                    ps.executeUpdate();
                }
            });
            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                                + "VALUES (?, 'reason', 'reason', NULL, ?)")) {
                    ps.setObject(1, taskId);
                    ps.setObject(2, ExchangeTestSupport.BASE_TIME);
                    ps.executeUpdate();
                }
            });
            assertSqlState("23503", () -> insertManualClosure(c, UUID.randomUUID(), "reason", operator));
            assertSqlState("23503", () -> insertManualClosure(c, taskId, "reason", UUID.randomUUID()));
        }
    }

    private static void insertManualClosure(Connection c, UUID taskId, String reason, UUID operator)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            ps.setObject(1, taskId);
            ps.setString(2, reason);
            ps.setString(3, reason.toLowerCase());
            ps.setObject(4, operator);
            ps.setObject(5, ExchangeTestSupport.BASE_TIME);
            ps.executeUpdate();
        }
    }
}
