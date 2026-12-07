package com.secreate.backend.migration.history;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Поведенческие проверки inbound_errors: ошибка без известного business_task_id
 * сохраняется, OPEN не требует resolved-полей, RESOLVED требует автора, время и
 * непустую причину, дубли ошибок допустимы, машинные токены классов и состояний
 * ограничены CHECK.
 */
class V3InboundErrorsTest extends HistoryMigrationTestBase {

    @Test
    void openErrorWithoutAnyIdentifiersIsStored() throws Exception {
        try (Connection c = openConnection()) {
            UUID taskLikeId = UUID.randomUUID();
            long id;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO inbound_errors (received_at, business_task_id, operation_id, result_id, error_class, "
                            + "diagnostic, sanitized_payload, auth_passed, status) "
                            + "VALUES (?, NULL, NULL, NULL, 'UNKNOWN_BUSINESS_TASK', 'задание не найдено', ?::jsonb, true, 'OPEN') "
                            + "RETURNING id")) {
                ps.setObject(1, utcNow());
                ps.setString(2, "{\"businessTaskId\":\"" + taskLikeId + "\",\"secretHeaderRemoved\":true}");
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    id = rs.getLong(1);
                }
            }

            assertThat(countRows(c, "inbound_errors", "WHERE id = ?", id)).isEqualTo(1);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT business_task_id, operation_id, result_id, auth_passed, status, "
                            + "sanitized_payload ->> 'businessTaskId' FROM inbound_errors WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getObject(1)).isNull();
                    assertThat(rs.getObject(2)).isNull();
                    assertThat(rs.getObject(3)).isNull();
                    assertThat(rs.getBoolean(4)).isTrue();
                    assertThat(rs.getString(5)).isEqualTo("OPEN");
                    assertThat(rs.getString(6)).isEqualTo(taskLikeId.toString());
                }
            }
        }
    }

    @Test
    void unauthenticatedErrorIsStoredAndNotReprocessableByData() throws Exception {
        try (Connection c = openConnection()) {
            long id = insertError(c, "UNAUTHENTICATED", false, "OPEN");
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT auth_passed FROM inbound_errors WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isFalse();
                }
            }
        }
    }

    @Test
    void openDoesNotRequireResolvedFields() {
        assertThatCode(() -> {
            try (Connection c = openConnection()) {
                insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            }
        }).doesNotThrowAnyException();
    }

    @Test
    void resolvedWithoutAuthorIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            long id = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> resolve(c, id, null, "причина", "причина"));
        }
    }

    @Test
    void resolvedWithoutResolvedAtIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "err_no_time", "OPERATOR");
            long id = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?, resolve_reason = 'причина', "
                                + "resolve_reason_norm = 'причина' WHERE id = ?")) {
                    ps.setObject(1, operator);
                    ps.setLong(2, id);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void resolvedWithEmptyOrOversizedReasonIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "err_reason_len", "OPERATOR");
            long emptyReason = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            long nullReason = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            long oversized = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");

            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> resolve(c, emptyReason, operator, "", ""));
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> resolve(c, nullReason, operator, null, null));
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> resolve(c, oversized, operator, "x".repeat(1001), "x".repeat(1001)));
        }
    }

    @Test
    void resolvedWithReasonButWithoutNormIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "err_no_norm", "OPERATOR");
            long id = insertError(c, "MALFORMED_PAYLOAD", true, "OPEN");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?, resolved_at = ?, "
                                + "resolve_reason = 'причина', resolve_reason_norm = NULL WHERE id = ?")) {
                    ps.setObject(1, operator);
                    ps.setObject(2, now);
                    ps.setLong(3, id);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void resolvedWithAllFieldsAndBoundaryReasonLengthIsAccepted() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "err_ok", "OPERATOR");
            long id = insertError(c, "UNKNOWN_BUSINESS_TASK", true, "OPEN");
            String reason = "р".repeat(1000);
            resolve(c, id, operator, reason, reason);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT status, resolved_by, resolve_reason FROM inbound_errors WHERE id = ?")) {
                ps.setLong(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("RESOLVED");
                    assertThat(rs.getObject(2)).isEqualTo(operator);
                    assertThat(rs.getString(3)).hasSize(1000);
                }
            }
        }
    }

    @Test
    void duplicateErrorsAreAllowed() throws Exception {
        try (Connection c = openConnection()) {
            UUID taskId = UUID.randomUUID();
            String payload = "{\"duplicate\":true}";
            for (int i = 0; i < 2; i++) {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO inbound_errors (received_at, business_task_id, error_class, diagnostic, "
                                + "sanitized_payload, auth_passed, status) "
                                + "VALUES (?, ?, 'MALFORMED_PAYLOAD', 'одинаковая диагностика', ?::jsonb, true, 'OPEN')")) {
                    ps.setObject(1, utcNow());
                    ps.setObject(2, taskId);
                    ps.setString(3, payload);
                    ps.executeUpdate();
                }
            }
            assertThat(countRows(c, "inbound_errors",
                    "WHERE business_task_id = ? AND diagnostic = 'одинаковая диагностика'", taskId)).isEqualTo(2);
        }
    }

    @Test
    void unknownErrorClassIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> insertError(c, "UNKNOWN_KIND", true, "OPEN"));
        }
    }

    @Test
    void unknownStatusIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> insertError(c, "MALFORMED_PAYLOAD", true, "CLOSED"));
        }
    }

    @Test
    void allContractErrorClassesAreAccepted() throws Exception {
        try (Connection c = openConnection()) {
            for (String errorClass : new String[]{
                    "MALFORMED_PAYLOAD", "UNKNOWN_BUSINESS_TASK", "UNAUTHENTICATED", "TEMPORARILY_UNPROCESSABLE"}) {
                insertError(c, errorClass, !"UNAUTHENTICATED".equals(errorClass), "OPEN");
            }
            assertThat(countRows(c, "inbound_errors", "WHERE status = 'OPEN'")).isGreaterThanOrEqualTo(4);
        }
    }

    private long insertError(Connection c, String errorClass, boolean authPassed, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO inbound_errors (received_at, error_class, diagnostic, sanitized_payload, auth_passed, status) "
                        + "VALUES (?, ?, 'диагностика', '{\"safe\":true}'::jsonb, ?, ?) RETURNING id")) {
            ps.setObject(1, utcNow());
            ps.setString(2, errorClass);
            ps.setBoolean(3, authPassed);
            ps.setString(4, status);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void resolve(Connection c, long id, UUID operator, String reason, String reasonNorm) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?, resolved_at = ?, "
                        + "resolve_reason = ?, resolve_reason_norm = ? WHERE id = ?")) {
            ps.setObject(1, operator);
            ps.setObject(2, OffsetDateTime.now(ZoneOffset.UTC));
            ps.setString(3, reason);
            ps.setString(4, reasonNorm);
            ps.setLong(5, id);
            ps.executeUpdate();
        }
    }
}
