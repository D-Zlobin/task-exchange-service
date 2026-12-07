package com.secreate.backend.migration.exchange;

import org.postgresql.util.PSQLException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Общие помощники профильных проверок WP-01-03: подготовка строк V1 (users, tasks),
 * вставка записей очереди и результатов и сверка ожидаемых SQLSTATE.
 */
final class ExchangeTestSupport {

    static final OffsetDateTime BASE_TIME = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private ExchangeTestSupport() {
    }

    static void assertSqlState(String expectedSqlState,
                               org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOf(PSQLException.class)
                .satisfies(e -> assertThat(((PSQLException) e).getSQLState()).isEqualTo(expectedSqlState));
    }

    static UUID insertUser(Connection c) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, "login-" + id);
            ps.setString(3, "hash-of-" + id);
            ps.setString(4, "OPERATOR");
            ps.setString(5, "Operator " + id);
            ps.setBoolean(6, true);
            ps.setObject(7, BASE_TIME);
            ps.executeUpdate();
        }
        return id;
    }

    static UUID insertTask(Connection c, UUID initiator) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setObject(2, initiator);
            ps.setString(3, "title-" + id);
            ps.setString(4, "description-" + id);
            ps.setObject(5, BASE_TIME);
            ps.executeUpdate();
        }
        return id;
    }

    static void insertQueueEntry(Connection c, UUID taskId, String exchangeState,
                                 OffsetDateTime nextAttemptAt, int attemptCount) throws SQLException {
        insertQueueEntry(c, taskId, exchangeState, nextAttemptAt, attemptCount, null);
    }

    static void insertQueueEntry(Connection c, UUID taskId, String exchangeState,
                                 OffsetDateTime nextAttemptAt, int attemptCount,
                                 String lastErrorClass) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, last_error_class, updated_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, taskId);
            ps.setString(2, exchangeState);
            ps.setObject(3, nextAttemptAt);
            ps.setInt(4, attemptCount);
            ps.setObject(5, lastErrorClass);
            ps.setObject(6, BASE_TIME);
            ps.executeUpdate();
        }
    }

    static UUID insertDeliveryOperation(Connection c, UUID taskId, int attemptNo, String trigger,
                                        UUID operatorId) throws SQLException {
        UUID operationId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                        + "operator_id, sent_at, request_payload, correlation_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)")) {
            ps.setObject(1, operationId);
            ps.setObject(2, taskId);
            ps.setInt(3, attemptNo);
            ps.setString(4, trigger);
            ps.setObject(5, operatorId);
            ps.setObject(6, BASE_TIME);
            ps.setString(7, "{\"businessTaskId\":\"" + taskId + "\",\"operationId\":\"" + operationId + "\"}");
            ps.setObject(8, UUID.randomUUID());
            ps.executeUpdate();
        }
        return operationId;
    }

    static UUID insertRun(Connection c, String mode, UUID operatorId, String status,
                          OffsetDateTime finishedAt) throws SQLException {
        UUID runId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reconciliation_runs (run_id, mode, operator_id, started_at, finished_at, status, "
                        + "cursor_before, cursor_after, fetched_count, inserted_count, duplicate_count, finding_count) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, runId);
            ps.setString(2, mode);
            ps.setObject(3, operatorId);
            ps.setObject(4, BASE_TIME);
            ps.setObject(5, finishedAt);
            ps.setString(6, status);
            ps.setLong(7, 0);
            ps.setLong(8, 10);
            ps.setInt(9, 10);
            ps.setInt(10, 5);
            ps.setInt(11, 3);
            ps.setInt(12, 2);
            ps.executeUpdate();
        }
        return runId;
    }

    static long insertReceivedResult(Connection c, UUID taskId, UUID resultId) throws SQLException {
        return insertReceivedResult(c, taskId, resultId, "CALLBACK", "EXECUTION", "SUCCESS",
                1, BASE_TIME, BASE_TIME, null, null);
    }

    static long insertReceivedResult(Connection c, UUID taskId, UUID resultId, String source, String origin,
                                     String outcome, long externalSeq, OffsetDateTime occurredAt,
                                     OffsetDateTime receivedAt, UUID operationId, UUID runId) throws SQLException {
        String payload = "SUCCESS".equals(outcome) ? "{\"report\":\"ok\"}" : null;
        String errorMessage = "FAILURE".equals(outcome) ? "execution failed" : null;
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin, "
                        + "external_seq, outcome, payload, error_message, occurred_at, received_at, source, "
                        + "reconciliation_run_id) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setObject(1, resultId);
            ps.setObject(2, taskId);
            ps.setObject(3, operationId);
            ps.setString(4, origin);
            ps.setLong(5, externalSeq);
            ps.setString(6, outcome);
            ps.setString(7, payload);
            ps.setString(8, errorMessage);
            ps.setObject(9, occurredAt);
            ps.setObject(10, receivedAt);
            ps.setString(11, source);
            ps.setObject(12, runId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong("id");
            }
        }
    }

    static long receiveSequenceOf(Connection c, long receivedResultId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT receive_sequence FROM received_results WHERE id = ?")) {
            ps.setLong(1, receivedResultId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    static int countResultsByResultId(Connection c, UUID resultId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM received_results WHERE result_id = ?")) {
            ps.setObject(1, resultId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    static void setLatestReceivedResult(Connection c, UUID taskId, Long receivedResultId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?")) {
            if (receivedResultId == null) {
                ps.setObject(1, null);
            } else {
                ps.setLong(1, receivedResultId);
            }
            ps.setObject(2, taskId);
            ps.executeUpdate();
        }
    }
}
