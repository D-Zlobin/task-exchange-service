package com.secreate.backend.migration.history;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Поведенческие проверки inbound_error_attempts: append-only попытки с уникальными
 * номерами в рамках ошибки, исходы SUCCESS/FAILED, ссылки на ошибку, оператора
 * и ключ действия.
 */
class V3InboundErrorAttemptsTest extends HistoryMigrationTestBase {

    @Test
    void attemptsWithUniqueNumbersAndOutcomesAreAppended() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_operator", "OPERATOR");

            insertAttempt(c, errorId, 1, operator, "SUCCESS", "обработано, ошибка закрыта");
            insertAttempt(c, errorId, 2, operator, "FAILED", "задание всё ещё не найдено");

            assertThat(countRows(c, "inbound_error_attempts", "WHERE inbound_error_id = ?", errorId)).isEqualTo(2);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT outcome, diagnostic FROM inbound_error_attempts WHERE inbound_error_id = ? "
                            + "ORDER BY attempt_no")) {
                ps.setLong(1, errorId);
                List<String> outcomes = new ArrayList<>();
                List<String> diagnostics = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        outcomes.add(rs.getString(1));
                        diagnostics.add(rs.getString(2));
                    }
                }
                assertThat(outcomes).containsExactly("SUCCESS", "FAILED");
                assertThat(diagnostics.get(0)).contains("закрыта");
            }
        }
    }

    @Test
    void duplicateAttemptNumberForSameErrorIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_dup", "OPERATOR");
            insertAttempt(c, errorId, 1, operator, "FAILED", "первая попытка");
            expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                    () -> insertAttempt(c, errorId, 1, operator, "SUCCESS", "повтор с тем же номером"));
        }
    }

    @Test
    void sameAttemptNumberForDifferentErrorsIsAllowed() throws Exception {
        try (Connection c = openConnection()) {
            long first = insertInboundError(c, "OPEN");
            long second = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_two_errors", "OPERATOR");
            insertAttempt(c, first, 1, operator, "FAILED", null);
            assertThatCode(() -> insertAttempt(c, second, 1, operator, "SUCCESS", null))
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void attemptForUnknownErrorIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "att_fk_error", "OPERATOR");
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                    () -> insertAttempt(c, 987654321L, 1, operator, "FAILED", "нет такой ошибки"));
        }
    }

    @Test
    void attemptWithUnknownOperatorIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID ghost = UUID.randomUUID();
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                    () -> insertAttempt(c, errorId, 1, ghost, "FAILED", "нет такого оператора"));
        }
    }

    @Test
    void unknownOutcomeIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_outcome", "OPERATOR");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id, outcome) "
                                + "VALUES (?, 1, ?, ?, 'PENDING')")) {
                    ps.setLong(1, errorId);
                    ps.setObject(2, utcNow());
                    ps.setObject(3, operator);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void nonPositiveAttemptNumberIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_zero", "OPERATOR");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> insertAttempt(c, errorId, 0, operator, "FAILED", null));
        }
    }

    @Test
    void attemptMayReferenceActionKey() throws Exception {
        try (Connection c = openConnection()) {
            long errorId = insertInboundError(c, "OPEN");
            UUID operator = insertUser(c, "att_key", "OPERATOR");
            long actionKeyId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO action_keys (actor_id, action, subject_error_id, idempotency_key, request_hash, created_at) "
                            + "VALUES (?, 'INBOUND_ERROR_REPROCESS', ?, 'att-key-1', ?, ?) RETURNING id")) {
                ps.setObject(1, operator);
                ps.setLong(2, errorId);
                ps.setString(3, "b".repeat(64));
                ps.setObject(4, utcNow());
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    actionKeyId = rs.getLong(1);
                }
            }
            insertAttempt(c, errorId, 1, operator, "SUCCESS", null, actionKeyId);

            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT action_key_id FROM inbound_error_attempts WHERE inbound_error_id = ? AND attempt_no = 1")) {
                ps.setLong(1, errorId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isEqualTo(actionKeyId);
                }
            }
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                    () -> insertAttempt(c, errorId, 2, operator, "FAILED", null, 987654321L));
        }
    }

    private void insertAttempt(Connection c, long errorId, int attemptNo, UUID operator, String outcome,
                               String diagnostic) throws SQLException {
        insertAttempt(c, errorId, attemptNo, operator, outcome, diagnostic, null);
    }

    private void insertAttempt(Connection c, long errorId, int attemptNo, UUID operator, String outcome,
                               String diagnostic, Long actionKeyId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id, action_key_id, "
                        + "outcome, diagnostic) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setLong(1, errorId);
            ps.setInt(2, attemptNo);
            ps.setObject(3, utcNow());
            ps.setObject(4, operator);
            if (actionKeyId == null) {
                ps.setObject(5, null);
            } else {
                ps.setLong(5, actionKeyId);
            }
            ps.setString(6, outcome);
            ps.setString(7, diagnostic);
            ps.executeUpdate();
        }
    }
}
