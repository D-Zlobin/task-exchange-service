package com.secreate.backend.migration.history;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Поведенческие проверки action_keys: четыре действия оператора (RETRY,
 * MANUAL_CLOSE, INBOUND_ERROR_REPROCESS, INBOUND_ERROR_RESOLVE), CHECK ровно
 * одного субъекта нужного типа, область уникальности
 * (actor, action, subject, key) с нормализацией NULL и машинные токены.
 */
class V3ActionKeysTest extends HistoryMigrationTestBase {

    @Test
    void allFourActionsWithProperSubjectsAreAccepted() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_initiator", "INITIATOR");
            UUID operator = insertUser(c, "act_operator", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Ключи действий");
            long errorId = insertInboundError(c, "OPEN");

            insertActionKey(c, operator, "RETRY", taskId, null, "act-retry-1");
            insertActionKey(c, operator, "MANUAL_CLOSE", taskId, null, "act-close-1");
            insertActionKey(c, operator, "INBOUND_ERROR_REPROCESS", null, errorId, "act-reprocess-1");
            insertActionKey(c, operator, "INBOUND_ERROR_RESOLVE", null, errorId, "act-resolve-1");

            assertThat(countRows(c, "action_keys", "WHERE actor_id = ?", operator)).isEqualTo(4);
        }
    }

    @Test
    void retryOrCloseWithoutTaskSubjectIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "act_no_task", "OPERATOR");
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertActionKey(c, operator, "RETRY", null, null, "act-no-subject"));
        }
    }

    @Test
    void taskActionWithErrorSubjectIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_wrong_a", "INITIATOR");
            UUID operator = insertUser(c, "act_wrong_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Неверный субъект");
            long errorId = insertInboundError(c, "OPEN");
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertActionKey(c, operator, "RETRY", taskId, errorId, "act-both-subjects"));
        }
    }

    @Test
    void errorActionWithTaskSubjectIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_wrong_c", "INITIATOR");
            UUID operator = insertUser(c, "act_wrong_d", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Неверный субъект ошибки");
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertActionKey(c, operator, "INBOUND_ERROR_RESOLVE", taskId, null, "act-task-for-error"));
        }
    }

    @Test
    void errorActionWithoutSubjectIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = insertUser(c, "act_no_error", "OPERATOR");
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertActionKey(c, operator, "INBOUND_ERROR_REPROCESS", null, null, "act-empty"));
        }
    }

    @Test
    void sameKeySameActorSameActionAndSubjectIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_dup_a", "INITIATOR");
            UUID operator = insertUser(c, "act_dup_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Повтор ключа");
            insertActionKey(c, operator, "RETRY", taskId, null, "act-dup-key");
            expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                    () -> insertActionKey(c, operator, "RETRY", taskId, null, "act-dup-key"));
        }
    }

    @Test
    void sameKeyWithDifferentActorActionOrSubjectIsAllowed() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_scope_a", "INITIATOR");
            UUID operatorOne = insertUser(c, "act_scope_b", "OPERATOR");
            UUID operatorTwo = insertUser(c, "act_scope_c", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Область ключа");
            long errorId = insertInboundError(c, "OPEN");

            insertActionKey(c, operatorOne, "RETRY", taskId, null, "act-shared-key");
            assertThatCode(() -> insertActionKey(c, operatorTwo, "RETRY", taskId, null, "act-shared-key"))
                    .as("другой оператор с тем же ключом").doesNotThrowAnyException();
            assertThatCode(() -> insertActionKey(c, operatorOne, "MANUAL_CLOSE", taskId, null, "act-shared-key"))
                    .as("то же действие другого типа").doesNotThrowAnyException();
            assertThatCode(() -> insertActionKey(c, operatorOne, "INBOUND_ERROR_RESOLVE", null, errorId, "act-shared-key"))
                    .as("другой тип субъекта (NULL-нормализация не мешает)").doesNotThrowAnyException();
        }
    }

    @Test
    void resultRefSnapshotIsStoredAsJsonb() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_ref_a", "INITIATOR");
            UUID operator = insertUser(c, "act_ref_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Снимок результата");
            long actionKeyId;
            String snapshot = "{\"operationId\":\"" + UUID.randomUUID() + "\",\"state\":\"PENDING_SEND\"}";
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO action_keys (actor_id, action, subject_task_id, idempotency_key, request_hash, "
                            + "result_ref, created_at) VALUES (?, 'RETRY', ?, 'act-ref-key', ?, ?::jsonb, ?) RETURNING id")) {
                ps.setObject(1, operator);
                ps.setObject(2, taskId);
                ps.setString(3, "c".repeat(64));
                ps.setString(4, snapshot);
                ps.setObject(5, utcNow());
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    actionKeyId = rs.getLong(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT result_ref ->> 'state' FROM action_keys WHERE id = ?")) {
                ps.setLong(1, actionKeyId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("PENDING_SEND");
                }
            }
        }
    }

    @Test
    void malformedRequestHashIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_hash_a", "INITIATOR");
            UUID operator = insertUser(c, "act_hash_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Хэш запроса");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO action_keys (actor_id, action, subject_task_id, idempotency_key, request_hash, created_at) "
                                + "VALUES (?, 'RETRY', ?, 'act-bad-hash', 'not-a-sha256', ?)")) {
                    ps.setObject(1, operator);
                    ps.setObject(2, taskId);
                    ps.setObject(3, utcNow());
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void keyLengthBoundsAreEnforced() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_len_a", "INITIATOR");
            UUID operator = insertUser(c, "act_len_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Длина ключа");
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertActionKey(c, operator, "RETRY", taskId, null, ""));
            // 256 символов отсекаются типом varchar(255) до срабатывания CHECK.
            expectSqlState("22001",
                    () -> insertActionKey(c, operator, "RETRY", taskId, null, "k".repeat(256)));
        }
    }

    @Test
    void unknownActionIsRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "act_enum_a", "INITIATOR");
            UUID operator = insertUser(c, "act_enum_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "Неизвестное действие");
            expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO action_keys (actor_id, action, subject_task_id, idempotency_key, request_hash, created_at) "
                                + "VALUES (?, 'CANCEL', ?, 'act-cancel', ?, ?)")) {
                    ps.setObject(1, operator);
                    ps.setObject(2, taskId);
                    ps.setString(3, "d".repeat(64));
                    ps.setObject(4, utcNow());
                    ps.executeUpdate();
                }
            });
        }
    }

    private void insertActionKey(Connection c, UUID actorId, String action, UUID taskId, Long errorId, String key)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO action_keys (actor_id, action, subject_task_id, subject_error_id, idempotency_key, "
                        + "request_hash, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, actorId);
            ps.setString(2, action);
            ps.setObject(3, taskId);
            if (errorId == null) {
                ps.setObject(4, null);
            } else {
                ps.setLong(4, errorId);
            }
            ps.setString(5, key);
            ps.setString(6, "e".repeat(64));
            ps.setObject(7, utcNow());
            ps.executeUpdate();
        }
    }
}
