package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Исправленный результат и повторная доставка на уровне БД эмулятора:
 * исправление создаёт новую запись result без изменения исполнения,
 * намеренный повтор result_id — новые команда и попытку доставки, при этом
 * запись результата, его статус доставки и счётчик исполнений не меняются.
 */
class CorrectedResultAndRedeliveryTest extends RegressionTestBase {

    @Test
    void correctedResultAppendsNewRowWithoutTouchingExecution() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "corrected-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "EXECUTION_SUCCEEDED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        insertExecution(connection, taskId, operationId, "SUCCESS");
        long originalSeq = insertExecutionResult(taskId, operationId, "AUTOMATIC", "PENDING");

        long correctedSeq = insertCorrectedResult(ownerId, taskId);

        assertThat(correctedSeq).isGreaterThan(originalSeq);
        assertThat(countRows(connection, "result")).isEqualTo(2);
        assertThat(countRows(connection, "execution")).isEqualTo(1);
        try (var statement = connection.createStatement();
             var rs = statement.executeQuery(
                     "SELECT source, origin_operation_id, created_by_owner_account_id FROM result WHERE seq = "
                             + correctedSeq)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("CORRECTED");
            assertThat(rs.getObject(2)).isNull();
            assertThat(rs.getLong(3)).isEqualTo(ownerId);
        }
        // Исправленный результат не может ссылаться на операцию-основание.
        long otherOperation = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertResult(taskId, otherOperation, "CORRECTED", "AUTOMATIC", "PENDING", ownerId));
        // Исправленный результат обязан иметь владельца-автора.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertResult(taskId, null, "CORRECTED", "AUTOMATIC", "PENDING", null));
    }

    @Test
    void repeatedDeliveryOfSameResultKeepsResultAndExecutionUntouched() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "redelivery-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "EXECUTION_SUCCEEDED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        insertExecution(connection, taskId, operationId, "SUCCESS");
        UUID resultId = UUID.randomUUID();
        long resultSeq = insertResultWithId(resultId, taskId, operationId, "EXECUTION", "AUTOMATIC", "PENDING", null);

        // Первая доставка: ручная команда владельца успешно доставила результат.
        long firstCommand = insertDeliveryCommand("MANUAL", ownerId);
        insertDeliveryAttempt(firstCommand, 0, resultSeq, "SUCCESS");
        markDelivered(resultSeq);
        String statusAfterFirstDelivery = deliveryStatusOf(resultSeq);

        // Намеренный повтор result_id: новая команда и новая попытка.
        long secondCommand = insertDeliveryCommand("MANUAL", ownerId);
        insertDeliveryAttempt(secondCommand, 0, resultSeq, "SUCCESS");

        assertThat(countRows(connection, "delivery_command")).isEqualTo(2);
        assertThat(countRows(connection, "delivery_attempt")).isEqualTo(2);
        // Запись результата и его статус не переписаны, новый result_id не создан.
        assertThat(countRows(connection, "result")).isEqualTo(1);
        assertThat(deliveryStatusOf(resultSeq)).isEqualTo(statusAfterFirstDelivery);
        assertThat(resultIdOf(resultSeq)).isEqualTo(resultId);
        // Однократное исполнение не затронуто повторной доставкой.
        assertThat(countRows(connection, "execution")).isEqualTo(1);
    }

    @Test
    void attemptsOfOneCommandHaveUniquePositions() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "positions-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "ACCEPTED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        long firstSeq = insertExecutionResult(taskId, operationId, "AUTOMATIC", "PENDING");
        long secondSeq = insertExecutionResult(taskId, operationId, "AUTOMATIC", "PENDING");

        long command = insertDeliveryCommand("MANUAL", ownerId);
        insertDeliveryAttempt(command, 0, firstSeq, "SUCCESS");
        insertDeliveryAttempt(command, 1, secondSeq, "SUCCESS");

        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertDeliveryAttempt(command, 1, firstSeq, "SUCCESS"));
        assertThat(countRows(connection, "delivery_attempt")).isEqualTo(2);
    }

    @Test
    void resultIdUniquenessIsEnforcedAcrossSources() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "unique-result-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "EXECUTION_SUCCEEDED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        UUID resultId = UUID.randomUUID();
        insertResultWithId(resultId, taskId, operationId, "EXECUTION", "AUTOMATIC", "PENDING", null);

        expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                () -> insertResultWithId(resultId, taskId, null, "CORRECTED", "MANUAL", "DELIVERED", ownerId));
        assertThat(countRows(connection, "result")).isEqualTo(1);
    }

    @Test
    void deliveryKeysReferenceCommandOrResultPerEndpoint() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "idem-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "ACCEPTED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        long resultSeq = insertExecutionResult(taskId, operationId, "MANUAL", "PENDING");
        long commandId = insertDeliveryCommand("MANUAL", ownerId);

        insertIdempotencyKey(ownerId, "RESULT_CREATE", "create-key", resultSeq, null);
        insertIdempotencyKey(ownerId, "RESULT_RELEASE", "release-key", null, commandId);
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                () -> insertIdempotencyKey(ownerId, "RESULT_CREATE", "create-key", resultSeq, null));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertIdempotencyKey(ownerId, "RESULT_CREATE", "bad-ref", 999_999L, null));

        // Нарушение ссылки эндпоинта: RESULT_CREATE обязан указывать на результат.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertIdempotencyKey(ownerId, "RESULT_CREATE", "wrong-ref", null, commandId));
    }

    // --- helpers ---

    private long insertExecutionResult(long taskId, long operationId, String deliveryMode, String deliveryStatus)
            throws Exception {
        return insertResult(taskId, operationId, "EXECUTION", deliveryMode, deliveryStatus, null);
    }

    private long insertCorrectedResult(long ownerId, long taskId) throws Exception {
        return insertResult(taskId, null, "CORRECTED", "MANUAL", "PENDING", ownerId);
    }

    private long insertResult(long taskId, Long operationId, String source, String deliveryMode,
                              String deliveryStatus, Long ownerId) throws Exception {
        return insertResultWithId(UUID.randomUUID(), taskId, operationId, source, deliveryMode, deliveryStatus,
                ownerId);
    }

    private long insertResultWithId(UUID resultId, long taskId, Long operationId, String source,
                                    String deliveryMode, String deliveryStatus, Long ownerId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload, occurred_at, "
                        + "created_at, created_under_preset, delivery_mode, delivery_status, created_by_owner_account_id) "
                        + "VALUES (?, ?, ?, ?, 'SUCCESS', '{}'::jsonb, now(), now(), 'NORMAL', ?, ?, ?) RETURNING seq")) {
            ps.setObject(1, resultId);
            ps.setLong(2, taskId);
            ps.setObject(3, operationId);
            ps.setString(4, source);
            ps.setString(5, deliveryMode);
            ps.setString(6, deliveryStatus);
            ps.setObject(7, ownerId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void markDelivered(long resultSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE result SET delivery_status = 'DELIVERED' WHERE seq = ?")) {
            ps.setLong(1, resultSeq);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private String deliveryStatusOf(long resultSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT delivery_status FROM result WHERE seq = ?")) {
            ps.setLong(1, resultSeq);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private UUID resultIdOf(long resultSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT result_id FROM result WHERE seq = ?")) {
            ps.setLong(1, resultSeq);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private long insertDeliveryCommand(String kind, Long ownerId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_command (kind, ordered_result_ids, created_at, created_by_owner_account_id, "
                        + "preset_at_command) VALUES (?, '[]'::jsonb, now(), ?, 'NORMAL') RETURNING id")) {
            ps.setString(1, kind);
            ps.setObject(2, ownerId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void insertDeliveryAttempt(long commandId, int position, long resultSeq, String status) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq, status, "
                        + "started_at, finished_at, http_status) VALUES (?, ?, ?, ?, now(), now(), 200)")) {
            ps.setLong(1, commandId);
            ps.setInt(2, position);
            ps.setLong(3, resultSeq);
            ps.setString(4, status);
            ps.executeUpdate();
        }
    }

    private void insertIdempotencyKey(long ownerId, String endpoint, String key,
                                      Long createdResultSeq, Long createdCommandId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO idempotency_key (endpoint, key, owner_account_id, request_hash, response_snapshot, "
                        + "created_result_seq, created_command_id, created_at) "
                        + "VALUES (?, ?, ?, 'hash', '{}'::jsonb, ?, ?, now())")) {
            ps.setString(1, endpoint);
            ps.setString(2, key);
            ps.setLong(3, ownerId);
            ps.setObject(4, createdResultSeq);
            ps.setObject(5, createdCommandId);
            ps.executeUpdate();
        }
    }
}
