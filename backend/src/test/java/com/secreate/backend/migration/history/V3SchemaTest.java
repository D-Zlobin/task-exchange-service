package com.secreate.backend.migration.history;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Статическая часть профильных проверок V3: типы uuid/timestamptz/jsonb, суррогатные
 * ключи identity, обязательность колонок, внешние ключи внутри схемы, фильтровые и
 * хронологические индексы модели и append-only права журналов.
 */
class V3SchemaTest extends HistoryMigrationTestBase {

    @Test
    void identifierTimeAndPayloadColumnsUseExpectedTypes() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(columnType(c, "inbound_errors", "id")).isEqualTo("bigint");
            assertThat(isIdentity(c, "inbound_errors", "id")).isTrue();
            assertThat(columnType(c, "inbound_errors", "received_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "inbound_errors", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "inbound_errors", "operation_id")).isEqualTo("uuid");
            assertThat(columnType(c, "inbound_errors", "result_id")).isEqualTo("uuid");
            assertThat(columnType(c, "inbound_errors", "sanitized_payload")).isEqualTo("jsonb");
            assertThat(columnType(c, "inbound_errors", "auth_passed")).isEqualTo("boolean");
            assertThat(columnType(c, "inbound_errors", "resolved_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "inbound_errors", "linked_business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "inbound_errors", "resolved_by")).isEqualTo("uuid");

            assertThat(columnType(c, "action_keys", "id")).isEqualTo("bigint");
            assertThat(isIdentity(c, "action_keys", "id")).isTrue();
            assertThat(columnType(c, "action_keys", "actor_id")).isEqualTo("uuid");
            assertThat(columnType(c, "action_keys", "subject_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "action_keys", "subject_error_id")).isEqualTo("bigint");
            assertThat(columnType(c, "action_keys", "idempotency_key")).isEqualTo("character varying(255)");
            assertThat(columnType(c, "action_keys", "request_hash")).isEqualTo("character(64)");
            assertThat(columnType(c, "action_keys", "result_ref")).isEqualTo("jsonb");
            assertThat(columnType(c, "action_keys", "created_at")).isEqualTo("timestamp with time zone");

            assertThat(columnType(c, "inbound_error_attempts", "id")).isEqualTo("bigint");
            assertThat(isIdentity(c, "inbound_error_attempts", "id")).isTrue();
            assertThat(columnType(c, "inbound_error_attempts", "inbound_error_id")).isEqualTo("bigint");
            assertThat(columnType(c, "inbound_error_attempts", "attempt_no")).isEqualTo("integer");
            assertThat(columnType(c, "inbound_error_attempts", "attempted_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "inbound_error_attempts", "actor_id")).isEqualTo("uuid");
            assertThat(columnType(c, "inbound_error_attempts", "action_key_id")).isEqualTo("bigint");

            assertThat(columnType(c, "task_history", "id")).isEqualTo("bigint");
            assertThat(isIdentity(c, "task_history", "id")).isTrue();
            assertThat(columnType(c, "task_history", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "task_history", "occurred_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "task_history", "actor_id")).isEqualTo("uuid");
            assertThat(columnType(c, "task_history", "operation_id")).isEqualTo("uuid");
            assertThat(columnType(c, "task_history", "received_result_id")).isEqualTo("bigint");
            assertThat(columnType(c, "task_history", "inbound_error_id")).isEqualTo("bigint");
            assertThat(columnType(c, "task_history", "run_id")).isEqualTo("uuid");
            assertThat(columnType(c, "task_history", "detail")).isEqualTo("jsonb");
        }
    }

    @Test
    void mandatoryColumnsAreNotNull() throws Exception {
        try (Connection c = openConnection()) {
            for (String column : new String[]{
                    "received_at", "error_class", "diagnostic", "sanitized_payload", "auth_passed", "status"}) {
                assertThat(isNullable(c, "inbound_errors", column)).as("inbound_errors.%s", column).isFalse();
            }
            for (String column : new String[]{
                    "business_task_id", "operation_id", "result_id", "linked_business_task_id",
                    "resolved_by", "resolved_at", "resolve_reason", "resolve_reason_norm"}) {
                assertThat(isNullable(c, "inbound_errors", column)).as("inbound_errors.%s", column).isTrue();
            }

            for (String column : new String[]{
                    "actor_id", "action", "idempotency_key", "request_hash", "created_at"}) {
                assertThat(isNullable(c, "action_keys", column)).as("action_keys.%s", column).isFalse();
            }
            for (String column : new String[]{"subject_task_id", "subject_error_id", "result_ref"}) {
                assertThat(isNullable(c, "action_keys", column)).as("action_keys.%s", column).isTrue();
            }

            for (String column : new String[]{
                    "inbound_error_id", "attempt_no", "attempted_at", "actor_id", "outcome"}) {
                assertThat(isNullable(c, "inbound_error_attempts", column))
                        .as("inbound_error_attempts.%s", column).isFalse();
            }
            for (String column : new String[]{"action_key_id", "diagnostic"}) {
                assertThat(isNullable(c, "inbound_error_attempts", column))
                        .as("inbound_error_attempts.%s", column).isTrue();
            }

            for (String column : new String[]{"business_task_id", "event_type", "occurred_at", "actor_kind"}) {
                assertThat(isNullable(c, "task_history", column)).as("task_history.%s", column).isFalse();
            }
            for (String column : new String[]{
                    "actor_id", "reason", "operation_id", "received_result_id", "inbound_error_id", "run_id", "detail"}) {
                assertThat(isNullable(c, "task_history", column)).as("task_history.%s", column).isTrue();
            }
        }
    }

    @Test
    void foreignKeysPointInsideTheSchema() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(foreignKeys(c, "inbound_errors"))
                    .containsExactlyInAnyOrder("inbound_errors_task_fkey", "inbound_errors_resolved_by_fkey");
            assertThat(foreignKeys(c, "action_keys"))
                    .containsExactlyInAnyOrder(
                            "action_keys_actor_fkey",
                            "action_keys_subject_task_fkey",
                            "action_keys_subject_error_fkey");
            assertThat(foreignKeys(c, "inbound_error_attempts"))
                    .containsExactlyInAnyOrder(
                            "inbound_error_attempts_error_fkey",
                            "inbound_error_attempts_actor_fkey",
                            "inbound_error_attempts_action_key_fkey");
            assertThat(foreignKeys(c, "task_history"))
                    .containsExactlyInAnyOrder(
                            "task_history_task_fkey",
                            "task_history_actor_fkey",
                            "task_history_operation_fkey",
                            "task_history_result_fkey",
                            "task_history_error_fkey",
                            "task_history_run_fkey");
        }
    }

    @Test
    void filterAndChronologyIndexesFromModelExist() throws Exception {
        try (Connection c = openConnection()) {
            for (String index : new String[]{
                    "inbound_errors_status_received_at_idx",
                    "inbound_errors_error_class_idx",
                    "inbound_errors_business_task_id_idx",
                    "inbound_errors_operation_id_idx",
                    "inbound_errors_result_id_idx"}) {
                assertThat(indexExists(c, "inbound_errors", index)).as("index %s", index).isTrue();
            }
            assertThat(indexExists(c, "action_keys", "action_keys_actor_action_subject_key_uidx")).isTrue();
            assertThat(indexExists(c, "inbound_error_attempts", "inbound_error_attempts_attempt_key")).isTrue();
            assertThat(indexExists(c, "task_history", "task_history_task_occurred_id_idx")).isTrue();
        }
    }

    @Test
    void appendOnlyJournalsRejectUpdateAndDeleteForNonOwnerRoles() throws Exception {
        UUID initiator;
        UUID operator;
        UUID taskId;
        long errorId;
        long historyId;
        long attemptId;
        long actionKeyId;
        try (Connection c = openConnection()) {
            initiator = insertUser(c, "priv_initiator", "INITIATOR");
            operator = insertUser(c, "priv_operator", "OPERATOR");
            taskId = insertTask(c, initiator, "Права на журналы");
            errorId = insertInboundError(c, "OPEN");
            historyId = insertHistoryRow(c, taskId, "TASK_CREATED", "SYSTEM");
            actionKeyId = insertActionKey(c, operator, "RETRY", taskId, null, "priv-key-1");
            attemptId = insertAttempt(c, errorId, operator, null);

            execute(c, "DROP ROLE IF EXISTS history_app_role");
            execute(c, "CREATE ROLE history_app_role LOGIN PASSWORD 'history_app_role_pwd'");
            execute(c, "GRANT USAGE ON SCHEMA public TO history_app_role");
            execute(c, "GRANT SELECT, INSERT ON task_history, inbound_error_attempts, action_keys TO history_app_role");
            execute(c, "GRANT SELECT, INSERT, UPDATE ON inbound_errors TO history_app_role");
        }

        String url = POSTGRES.getJdbcUrl();
        try (Connection app = DriverManager.getConnection(url, "history_app_role", "history_app_role_pwd")) {
            // INSERT разрешён append-only журналам (в т.ч. чтение identity-последовательностей через PUBLIC).
            assertThatCode(() -> insertHistoryRow(app, taskId, "QUEUED", "SYSTEM")).doesNotThrowAnyException();
            assertThatCode(() -> insertActionKey(
                    app, operator, "INBOUND_ERROR_REPROCESS", null, errorId, "priv-key-2")).doesNotThrowAnyException();

            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "UPDATE task_history SET reason = 'правка' WHERE id = " + historyId));
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "DELETE FROM task_history WHERE id = " + historyId));
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "UPDATE inbound_error_attempts SET outcome = 'FAILED' WHERE id = " + attemptId));
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "DELETE FROM inbound_error_attempts WHERE id = " + attemptId));
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "UPDATE action_keys SET result_ref = '{}'::jsonb WHERE id = " + actionKeyId));
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "DELETE FROM action_keys WHERE id = " + actionKeyId));
            // inbound_errors допускает UPDATE (единственный переход OPEN -> RESOLVED), но не DELETE.
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> execute(
                    app, "UPDATE inbound_errors SET resolve_reason = 'x' WHERE id = " + errorId));
            assertThatCode(() -> execute(
                    app, "UPDATE inbound_errors SET diagnostic = 'уточнено' WHERE id = " + errorId))
                    .doesNotThrowAnyException();
            expectSqlState(SQLSTATE_INSUFFICIENT_PRIVILEGE,
                    () -> execute(app, "DELETE FROM inbound_errors WHERE id = " + errorId));
        }

        try (Connection c = openConnection()) {
            execute(c, "REVOKE ALL ON task_history, inbound_error_attempts, action_keys, inbound_errors FROM history_app_role");
            execute(c, "REVOKE USAGE ON SCHEMA public FROM history_app_role");
            execute(c, "DROP ROLE history_app_role");
        }
    }

    private long insertHistoryRow(Connection c, UUID taskId, String eventType, String actorKind) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind) "
                        + "VALUES (?, ?, ?, ?) RETURNING id")) {
            ps.setObject(1, taskId);
            ps.setString(2, eventType);
            ps.setObject(3, utcNow());
            ps.setString(4, actorKind);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private long insertActionKey(Connection c, UUID actorId, String action, UUID taskId, Long errorId, String key)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO action_keys (actor_id, action, subject_task_id, subject_error_id, idempotency_key, "
                        + "request_hash, created_at) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
            ps.setObject(1, actorId);
            ps.setString(2, action);
            ps.setObject(3, taskId);
            if (errorId == null) {
                ps.setObject(4, null);
            } else {
                ps.setLong(4, errorId);
            }
            ps.setString(5, key);
            ps.setString(6, "a".repeat(64));
            ps.setObject(7, utcNow());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private long insertAttempt(Connection c, long errorId, UUID actorId, Long actionKeyId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id, action_key_id, outcome) "
                        + "VALUES (?, 9, ?, ?, ?, 'FAILED') RETURNING id")) {
            ps.setLong(1, errorId);
            ps.setObject(2, utcNow());
            ps.setObject(3, actorId);
            if (actionKeyId == null) {
                ps.setObject(4, null);
            } else {
                ps.setLong(4, actionKeyId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private String columnType(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT data_type, character_maximum_length, udt_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                String dataType = rs.getString(1);
                if ("jsonb".equals(rs.getString(3))) {
                    return "jsonb";
                }
                long maxLength = rs.getLong(2);
                return rs.wasNull() ? dataType : dataType + "(" + maxLength + ")";
            }
        }
    }

    private boolean isIdentity(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT is_identity FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                return "YES".equals(rs.getString(1));
            }
        }
    }

    private boolean isNullable(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                return "YES".equals(rs.getString(1));
            }
        }
    }

    private Set<String> foreignKeys(Connection c, String table) throws SQLException {
        Set<String> names = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT constraint_name FROM information_schema.table_constraints "
                        + "WHERE table_schema = 'public' AND table_name = ? AND constraint_type = 'FOREIGN KEY'")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }
}
