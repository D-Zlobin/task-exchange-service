package com.secreate.backend.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ключевые уникальности и ссылочные связи между группами миграций основной БД:
 * V1 (users/tasks/creation_keys), V2 (очередь, операции, результаты, сверка),
 * V3 (ошибки, ключи действий, история). Включая указатель
 * tasks.latest_received_result_id и ссылки task_history/action_keys.
 */
class CrossGroupConstraintsTest extends RegressionTestBase {

    @Test
    void latestReceivedResultPointerFollowsResultsTableFromV2() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "latest-result", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Указатель результата");
        long resultRowId = insertReceivedResult(taskId, null, "CALLBACK", null, UUID.randomUUID(), 0);

        setLatestReceivedResult(taskId, resultRowId);
        assertThat(latestReceivedResultOf(taskId)).isEqualTo(resultRowId);

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> setLatestReceivedResult(taskId, resultRowId + 1_000_000));
    }

    @Test
    void taskHistoryReferencesOperationsResultsErrorsAndRunsAcrossV2AndV3() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "history-actor", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "История сквозная");
        UUID operationId = insertDeliveryOperation(connection, taskId, 1);
        UUID runId = insertReconciliationRun(connection, "RUNNING");
        UUID resultId = UUID.randomUUID();
        long resultRowId = insertReceivedResult(taskId, null, "RECONCILIATION", runId, resultId, 0);
        long errorId = insertInboundError(taskId, operationId, resultId);
        insertTaskHistory(taskId, "RESULT_RECEIVED", initiator, operationId, resultRowId, errorId, runId);

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertTaskHistory(taskId, "RESULT_RECEIVED", initiator,
                        UUID.randomUUID(), null, null, null));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertTaskHistory(taskId, "RESULT_RECEIVED", initiator,
                        null, resultRowId + 1_000_000, null, null));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertTaskHistory(taskId, "RESULT_RECEIVED", initiator,
                        null, null, errorId + 1_000_000, null));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertTaskHistory(taskId, "RESULT_RECEIVED", initiator,
                        null, null, null, UUID.randomUUID()));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertTaskHistory(taskId, "RESULT_RECEIVED", UUID.randomUUID(),
                        null, null, null, null));
    }

    @Test
    void actionKeysBindV1UsersV1TasksAndV3ErrorsWithSingleSubject() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "action-keys", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Ключ действия над заданием");
        long errorId = insertInboundError(null, null, null);

        insertActionKey(initiator, "RETRY", taskId, null, "retry-key");
        insertActionKey(initiator, "INBOUND_ERROR_RESOLVE", null, errorId, "resolve-key");

        expectSqlState(SQLSTATE_UNIQUE_VIOLATION,
                () -> insertActionKey(initiator, "RETRY", taskId, null, "retry-key"));
        // Тот же ключ другого инициатора не конфликтует.
        UUID otherInitiator = insertUser(connection, "action-keys-2", "INITIATOR");
        insertActionKey(otherInitiator, "RETRY", taskId, null, "retry-key");

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertActionKey(initiator, "MANUAL_CLOSE", UUID.randomUUID(), null, "close-key"));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertActionKey(initiator, "INBOUND_ERROR_REPROCESS", null, errorId + 1_000_000,
                        "reprocess-key"));
        // Нарушение «ровно один субъект нужного типа»: RETRY с ошибкой вместо задания.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertActionKey(initiator, "RETRY", null, errorId, "bad-subject-key"));
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertActionKey(initiator, "INBOUND_ERROR_RESOLVE", taskId, null, "bad-subject-key-2"));
    }

    @Test
    void attemptsReferenceErrorsAndActionKeysFromV3() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "attempts", "OPERATOR");
        long errorId = insertInboundError(null, null, null);
        long actionKeyId = insertActionKeyReturningId(initiator, "INBOUND_ERROR_REPROCESS", null, errorId,
                "attempt-key");

        insertErrorAttempt(errorId, 1, initiator, actionKeyId, "SUCCESS");
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertErrorAttempt(errorId, 1, initiator, null, "FAILED"));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertErrorAttempt(errorId + 1_000_000, 2, initiator, null, "FAILED"));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertErrorAttempt(errorId, 3, initiator, actionKeyId + 1_000_000, "FAILED"));
    }

    @Test
    void resultsAndFindingsKeepForeignKeysAcrossV2Groups() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "results-fk", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "FK результатов");
        UUID runId = insertReconciliationRun(connection, "RUNNING");

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertReceivedResult(UUID.randomUUID(), null, "CALLBACK", null, UUID.randomUUID(), 0));
        long resultRowId = insertReceivedResult(taskId, null, "RECONCILIATION", runId, UUID.randomUUID(), 0);
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> linkResultToRun(resultRowId, UUID.randomUUID()));

        insertFinding(runId, taskId, UUID.randomUUID());
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> insertFinding(UUID.randomUUID(), taskId, null));
    }

    @Test
    void creationKeyUniquenessStaysScopedPerInitiatorAcrossRuns() throws Exception {
        migrateFullChain();
        UUID first = insertUser(connection, "ck-first", "INITIATOR");
        UUID second = insertUser(connection, "ck-second", "INITIATOR");
        UUID taskOfFirst = insertTask(connection, first, "Ключ первого");
        UUID taskOfSecond = insertTask(connection, second, "Ключ второго");

        insertCreationKey(first, "same-key", taskOfFirst);
        insertCreationKey(second, "same-key", taskOfSecond);
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertCreationKey(first, "same-key", taskOfSecond));
        // Одно задание не может ссылаться на два ключа создания.
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertCreationKey(second, "other-key", taskOfSecond));
    }

    // --- helpers: V2/V3 inserts used only by this suite ---

    private long insertReceivedResult(UUID taskId, UUID operationId, String source, UUID reconciliationRunId,
                                      UUID resultId, long externalSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin, external_seq, "
                        + "outcome, payload, occurred_at, received_at, source, reconciliation_run_id) "
                        + "VALUES (?, ?, ?, 'EXECUTION', ?, 'SUCCESS', '{}'::jsonb, ?, ?, ?, ?) RETURNING id")) {
            ps.setObject(1, resultId);
            ps.setObject(2, taskId);
            ps.setObject(3, operationId);
            ps.setLong(4, externalSeq);
            ps.setObject(5, utcNow());
            ps.setObject(6, utcNow());
            ps.setString(7, source);
            ps.setObject(8, reconciliationRunId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void linkResultToRun(long resultRowId, UUID runId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE received_results SET reconciliation_run_id = ? WHERE id = ?")) {
            ps.setObject(1, runId);
            ps.setLong(2, resultRowId);
            ps.executeUpdate();
        }
    }

    private void setLatestReceivedResult(UUID taskId, long resultRowId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?")) {
            ps.setLong(1, resultRowId);
            ps.setObject(2, taskId);
            ps.executeUpdate();
        }
    }

    private Long latestReceivedResultOf(UUID taskId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?")) {
            ps.setObject(1, taskId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, Long.class);
            }
        }
    }

    private long insertInboundError(UUID taskId, UUID operationId, UUID resultId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO inbound_errors (received_at, business_task_id, operation_id, result_id, error_class, "
                        + "diagnostic, sanitized_payload, auth_passed, status) "
                        + "VALUES (?, ?, ?, ?, 'UNKNOWN_BUSINESS_TASK', 'регрессия', '{}'::jsonb, true, 'OPEN') "
                        + "RETURNING id")) {
            ps.setObject(1, utcNow());
            ps.setObject(2, taskId);
            ps.setObject(3, operationId);
            ps.setObject(4, resultId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void insertTaskHistory(UUID taskId, String eventType, UUID actorId, UUID operationId,
                                   Long resultRowId, Long errorId, UUID runId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, actor_id, "
                        + "operation_id, received_result_id, inbound_error_id, run_id) "
                        + "VALUES (?, ?, ?, 'USER', ?, ?, ?, ?, ?)")) {
            ps.setObject(1, taskId);
            ps.setString(2, eventType);
            ps.setObject(3, utcNow());
            ps.setObject(4, actorId);
            ps.setObject(5, operationId);
            ps.setObject(6, resultRowId);
            ps.setObject(7, errorId);
            ps.setObject(8, runId);
            ps.executeUpdate();
        }
    }

    private void insertActionKey(UUID actor, String action, UUID subjectTaskId, Long subjectErrorId, String key)
            throws Exception {
        insertActionKeyReturningId(actor, action, subjectTaskId, subjectErrorId, key);
    }

    private long insertActionKeyReturningId(UUID actor, String action, UUID subjectTaskId, Long subjectErrorId,
                                            String key) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO action_keys (actor_id, action, subject_task_id, subject_error_id, idempotency_key, "
                        + "request_hash, created_at) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
            ps.setObject(1, actor);
            ps.setString(2, action);
            ps.setObject(3, subjectTaskId);
            ps.setObject(4, subjectErrorId);
            ps.setString(5, key);
            ps.setString(6, "a".repeat(64));
            ps.setObject(7, utcNow());
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void insertErrorAttempt(long errorId, int attemptNo, UUID actor, Long actionKeyId, String outcome)
            throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id, "
                        + "action_key_id, outcome) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setLong(1, errorId);
            ps.setInt(2, attemptNo);
            ps.setObject(3, utcNow());
            ps.setObject(4, actor);
            ps.setObject(5, actionKeyId);
            ps.setString(6, outcome);
            ps.executeUpdate();
        }
    }

    private void insertFinding(UUID runId, UUID taskId, UUID resultId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO reconciliation_findings (run_id, type, business_task_id, result_id, detail, status) "
                        + "VALUES (?, 'MISSING_INBOUND_RESULT', ?, ?, 'регрессия', 'OPEN')")) {
            ps.setObject(1, runId);
            ps.setObject(2, taskId);
            ps.setObject(3, resultId);
            ps.executeUpdate();
        }
    }

    private void insertCreationKey(UUID initiator, String key, UUID taskId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO creation_keys (initiator_id, idempotency_key, request_hash, business_task_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            ps.setObject(1, initiator);
            ps.setString(2, key);
            ps.setString(3, "b".repeat(64));
            ps.setObject(4, taskId);
            ps.setObject(5, utcNow());
            ps.executeUpdate();
        }
    }
}
