package com.secreate.backend.operator.actions;

import com.secreate.backend.integration.results.InboundErrorRecorder;
import com.secreate.backend.integration.results.ReceivedResultRepository;
import com.secreate.backend.integration.results.ResultProcessingService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Правила ручных retry/manual-close на реальной PostgreSQL 16 (WP-03-10):
 * матрица переходов, ключи идемпотентности action_keys с request_hash,
 * неизменность первого закрытия, отсутствие факта внешнего успеха при
 * закрытии и приём поздних результатов после закрытия общим обработчиком
 * WP-03-07. Управляемые часы фиксируют время действий.
 */
class OperatorTaskActionServicePostgresTest extends OperatorActionsTestDatabase {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

    private record Fixture(DataSource dataSource, JdbcTemplate jdbc, OperatorTaskActionService service,
                           UUID initiatorId, UUID operatorId, String operatorLogin) {
    }

    private Fixture fixture() {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        String operatorLogin = "operator-" + UUID.randomUUID();
        UUID operatorId = insertUser(jdbc, operatorLogin, "OPERATOR");
        UUID initiatorId = insertUser(jdbc, "initiator-" + UUID.randomUUID(), "INITIATOR");
        return new Fixture(dataSource, jdbc, service(dataSource, new TestClock(T0)),
                initiatorId, operatorId, operatorLogin);
    }

    // ---------- retry ----------

    @Test
    void retrySchedulesImmediateManualRetryWithPersistedTrigger() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);

        var result = f.service().retry(f.operatorLogin(), taskId, "retry-key-1");

        assertThat(result.replayed()).isFalse();
        QueueRow queue = queueRow(f.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(queue.nextAttemptAt()).isEqualTo(at(T0));
        assertThat(queue.pendingTrigger()).isEqualTo("MANUAL_RETRY");
        assertThat(queue.pendingOperatorId()).isEqualTo(f.operatorId());
        assertThat(queue.attemptCount()).isZero();

        List<ActionKeyRow> keys = actionKeys(f.jdbc(), taskId);
        assertThat(keys).hasSize(1);
        assertThat(keys.get(0).action()).isEqualTo("RETRY");
        assertThat(keys.get(0).idempotencyKey()).isEqualTo("retry-key-1");
        assertThat(keys.get(0).requestHash()).matches("^[0-9a-f]{64}$");

        List<HistoryRow> history = history(f.jdbc(), taskId);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).eventType()).isEqualTo("RETRY_REQUESTED");
        assertThat(history.get(0).actorKind()).isEqualTo("USER");
        assertThat(history.get(0).actorId()).isEqualTo(f.operatorId());
    }

    @Test
    void retryMakesScheduledTemporaryRetryImmediate() {
        Fixture f = fixture();
        OffsetDateTime future = at(T0.plusSeconds(3600));
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RETRY", 3, future);

        f.service().retry(f.operatorLogin(), taskId, "retry-key-2");

        QueueRow queue = queueRow(f.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(queue.nextAttemptAt()).isEqualTo(at(T0));
        assertThat(queue.attemptCount()).isEqualTo(3);
        assertThat(queue.pendingTrigger()).isEqualTo("MANUAL_RETRY");
    }

    @Test
    void retryIsAllowedInWaitingResultActionRequiredAndCompletedWithFailure() {
        Fixture f = fixture();
        UUID waitingResult = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);
        UUID actionRequired = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "ACTION_REQUIRED", 1, null);
        UUID completedWithFailure = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PROCESSING_COMPLETED", 1, null);
        insertActualResult(f.jdbc(), completedWithFailure, "FAILURE");

        f.service().retry(f.operatorLogin(), waitingResult, "k1");
        f.service().retry(f.operatorLogin(), actionRequired, "k2");
        f.service().retry(f.operatorLogin(), completedWithFailure, "k3");

        for (UUID taskId : List.of(waitingResult, actionRequired, completedWithFailure)) {
            QueueRow queue = queueRow(f.jdbc(), taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
            assertThat(queue.nextAttemptAt()).isEqualTo(at(T0));
            assertThat(queue.pendingTrigger()).isEqualTo("MANUAL_RETRY");
        }
    }

    @Test
    void retryReplayWithSameKeyHasNoSideEffects() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);

        var first = f.service().retry(f.operatorLogin(), taskId, "retry-key-3");
        var replay = f.service().retry(f.operatorLogin(), taskId, "retry-key-3");

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(f.jdbc(), taskId)).containsExactly("RETRY_REQUESTED");
    }

    @Test
    void retryWithNewKeyIsSeparateIntentionalAction() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);

        f.service().retry(f.operatorLogin(), taskId, "retry-key-4a");
        f.service().retry(f.operatorLogin(), taskId, "retry-key-4b");

        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(2);
        assertThat(historyEventTypes(f.jdbc(), taskId))
                .containsExactly("RETRY_REQUESTED", "RETRY_REQUESTED");
    }

    @Test
    void retryOnManuallyClosedTaskIsConflict() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-1", "Дубль задания");

        assertThatThrownBy(() -> f.service().retry(f.operatorLogin(), taskId, "retry-key-5"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                });
        assertThat(queueRow(f.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
        // Отказ не расходует ключ: записей RETRY нет.
        assertThat(actionKeys(f.jdbc(), taskId)).extracting(ActionKeyRow::action)
                .containsExactly("MANUAL_CLOSE");
    }

    @Test
    void retryWithActualSuccessIsConflictAndDoesNotConsumeKey() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PROCESSING_COMPLETED", 1, null);
        insertActualResult(f.jdbc(), taskId, "SUCCESS");

        assertThatThrownBy(() -> f.service().retry(f.operatorLogin(), taskId, "retry-key-6"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                });
        assertThat(actionKeys(f.jdbc(), taskId)).isEmpty();
        assertThat(history(f.jdbc(), taskId)).isEmpty();

        // Поздняя актуальная ошибка пересчитывает доступность: тот же ключ теперь проходит.
        insertActualResult(f.jdbc(), taskId, "FAILURE");
        var result = f.service().retry(f.operatorLogin(), taskId, "retry-key-6");
        assertThat(result.replayed()).isFalse();
        assertThat(queueRow(f.jdbc(), taskId).pendingTrigger()).isEqualTo("MANUAL_RETRY");
    }

    @Test
    void retryReplayWithOriginalKeyStillWorksAfterClose() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);
        f.service().retry(f.operatorLogin(), taskId, "retry-key-7");
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-2", "Считать выполненным");

        var replay = f.service().retry(f.operatorLogin(), taskId, "retry-key-7");

        assertThat(replay.replayed()).isTrue();
        assertThat(queueRow(f.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
        assertThat(actionKeys(f.jdbc(), taskId)).extracting(ActionKeyRow::action)
                .containsExactlyInAnyOrder("RETRY", "MANUAL_CLOSE");
    }

    @Test
    void retryOfUnknownTaskIsNotFoundAndUnknownOperatorUnauthorized() {
        Fixture f = fixture();

        assertThatThrownBy(() -> f.service().retry(f.operatorLogin(), UUID.randomUUID(), "retry-key-8"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(404);
                    assertThat(e.code()).isEqualTo("NOT_FOUND");
                });
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);
        assertThatThrownBy(() -> f.service().retry("no-such-operator", taskId, "retry-key-9"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(401);
                    assertThat(e.code()).isEqualTo("UNAUTHORIZED");
                });
    }

    // ---------- manual-close ----------

    @Test
    void closeFixesReasonAuthorTimeAndLeavesQueueWithoutPendingTrigger() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RETRY", 2, at(T0.plusSeconds(60)));
        f.service().retry(f.operatorLogin(), taskId, "retry-key-10");

        var result = f.service().manualClose(f.operatorLogin(), taskId, "close-key-3", "Внешний сервис не нужен");

        assertThat(result.replayed()).isFalse();
        ClosureRow closure = closureRow(f.jdbc(), taskId);
        assertThat(closure.reason()).isEqualTo("Внешний сервис не нужен");
        assertThat(closure.reasonNorm()).isEqualTo("внешний сервис не нужен");
        assertThat(closure.closedBy()).isEqualTo(f.operatorId());
        assertThat(closure.closedAt()).isEqualTo(at(T0));

        QueueRow queue = queueRow(f.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
        assertThat(queue.nextAttemptAt()).isNull();
        assertThat(queue.pendingTrigger()).isNull();
        assertThat(queue.pendingOperatorId()).isNull();

        assertThat(actionKeys(f.jdbc(), taskId)).extracting(ActionKeyRow::action)
                .containsExactly("RETRY", "MANUAL_CLOSE");
        List<HistoryRow> history = history(f.jdbc(), taskId);
        assertThat(history).extracting(HistoryRow::eventType)
                .containsExactly("RETRY_REQUESTED", "MANUALLY_CLOSED");
        HistoryRow closed = history.get(1);
        assertThat(closed.actorKind()).isEqualTo("USER");
        assertThat(closed.actorId()).isEqualTo(f.operatorId());
        assertThat(closed.reason()).isEqualTo("Внешний сервис не нужен");

        // Ручное закрытие не создаёт факт внешнего успеха.
        Boolean accepted = f.jdbc().queryForObject(
                "SELECT accepted_at IS NOT NULL FROM tasks WHERE business_task_id = ?", Boolean.class, taskId);
        assertThat(accepted).isFalse();
        Boolean hasResult = f.jdbc().queryForObject(
                "SELECT latest_received_result_id IS NOT NULL FROM tasks WHERE business_task_id = ?",
                Boolean.class, taskId);
        assertThat(hasResult).isFalse();
    }

    @Test
    void closeTrimsReasonBeforeStoring() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "ACTION_REQUIRED", 1, null);

        f.service().manualClose(f.operatorLogin(), taskId, "close-key-4", "  Не  удалось   связаться  ");

        ClosureRow closure = closureRow(f.jdbc(), taskId);
        assertThat(closure.reason()).isEqualTo("Не  удалось   связаться");
        assertThat(closure.reasonNorm()).isEqualTo("не удалось связаться");
    }

    @Test
    void closeReplayWithSameKeyHasNoSideEffects() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);

        f.service().manualClose(f.operatorLogin(), taskId, "close-key-5", "Дубль");
        var replay = f.service().manualClose(f.operatorLogin(), taskId, "close-key-5", "Дубль");

        assertThat(replay.replayed()).isTrue();
        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(f.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
    }

    @Test
    void closeWithSameKeyAndDifferentReasonIsIdempotencyConflict() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-6", "Первая причина");

        assertThatThrownBy(() -> f.service().manualClose(f.operatorLogin(), taskId, "close-key-6", "Другая причина"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
                });
        assertThat(closureRow(f.jdbc(), taskId).reason()).isEqualTo("Первая причина");
        assertThat(historyEventTypes(f.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
    }

    @Test
    void closeWithNewKeyAndSameNormalizedReasonIsReplayWithoutNewEvent() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-7", "Не удалось связаться");
        ClosureRow first = closureRow(f.jdbc(), taskId);
        String otherOperator = "operator-2-" + UUID.randomUUID();
        insertUser(f.jdbc(), otherOperator, "OPERATOR");

        // Другой оператор, новый ключ, причина отличается регистром и пробелами.
        var replay = f.service().manualClose(otherOperator, taskId, "close-key-8", "  НЕ УДАЛОСЬ   СВЯЗАТЬСЯ ");

        assertThat(replay.replayed()).isTrue();
        ClosureRow after = closureRow(f.jdbc(), taskId);
        assertThat(after.reason()).isEqualTo(first.reason());
        assertThat(after.closedBy()).isEqualTo(first.closedBy());
        assertThat(after.closedAt()).isEqualTo(first.closedAt());
        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(f.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
    }

    @Test
    void closeWithNewKeyAndDifferentReasonIsConflictAndFirstClosureIsImmutable() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_SEND", 0, null);
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-9", "Первая причина");
        ClosureRow first = closureRow(f.jdbc(), taskId);

        assertThatThrownBy(() -> f.service().manualClose(f.operatorLogin(), taskId, "close-key-10", "Вторая причина"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("CONFLICT");
                });

        ClosureRow after = closureRow(f.jdbc(), taskId);
        assertThat(after.reason()).isEqualTo(first.reason());
        assertThat(after.closedBy()).isEqualTo(first.closedBy());
        assertThat(after.closedAt()).isEqualTo(first.closedAt());
        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(f.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
    }

    @Test
    void closeWithActualSuccessIsConflict() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PROCESSING_COMPLETED", 1, null);
        insertActualResult(f.jdbc(), taskId, "SUCCESS");

        assertThatThrownBy(() -> f.service().manualClose(f.operatorLogin(), taskId, "close-key-11", "Причина"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                });
        assertThat(closureRow(f.jdbc(), taskId)).isNull();
        assertThat(actionKeys(f.jdbc(), taskId)).isEmpty();
        assertThat(queueRow(f.jdbc(), taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
    }

    @Test
    void closeWithActualFailureIsAllowed() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PROCESSING_COMPLETED", 1, null);
        insertActualResult(f.jdbc(), taskId, "FAILURE");

        var result = f.service().manualClose(f.operatorLogin(), taskId, "close-key-12", "Ошибка не воспроизводится");

        assertThat(result.replayed()).isFalse();
        assertThat(queueRow(f.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
    }

    @Test
    void closeOfUnknownTaskIsNotFound() {
        Fixture f = fixture();

        assertThatThrownBy(() -> f.service().manualClose(f.operatorLogin(), UUID.randomUUID(), "close-key-13", "Причина"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(404);
                    assertThat(e.code()).isEqualTo("NOT_FOUND");
                });
    }

    @Test
    void lateResultAfterCloseIsAcceptedAndClosureIsPreserved() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);
        f.service().manualClose(f.operatorLogin(), taskId, "close-key-14", "Закрыто до ответа");
        ClosureRow closure = closureRow(f.jdbc(), taskId);

        ResultProcessingService results = new ResultProcessingService(
                new DataSourceTransactionManager(f.dataSource()),
                new ReceivedResultRepository(f.jdbc()),
                new InboundErrorRecorder(f.jdbc()),
                new TestClock(T0.plusSeconds(30)));
        String message = "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + taskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"processed\":true},"
                + "\"occurredAt\":\"" + T0.plusSeconds(20) + "\",\"sequence\":501}";
        var acceptance = results.receive(message);

        assertThat(acceptance.accepted()).isTrue();
        // Поздний результат меняет фактическое состояние, но не отменяет закрытие.
        String actualOutcome = f.jdbc().queryForObject(
                "SELECT rr.outcome FROM tasks t JOIN received_results rr ON rr.id = t.latest_received_result_id "
                        + "WHERE t.business_task_id = ?", String.class, taskId);
        assertThat(actualOutcome).isEqualTo("SUCCESS");
        QueueRow queue = queueRow(f.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
        assertThat(closureRow(f.jdbc(), taskId)).isEqualTo(closure);
        assertThat(historyEventTypes(f.jdbc(), taskId))
                .containsExactly("MANUALLY_CLOSED", "RESULT_RECEIVED");

        // Актуальный успех после закрытия: повторное закрытие с той же причиной остаётся replay,
        // новая причина и retry отклоняются.
        assertThat(f.service().manualClose(f.operatorLogin(), taskId, "close-key-15", "Закрыто до ответа")
                .replayed()).isTrue();
        assertThatThrownBy(() -> f.service().retry(f.operatorLogin(), taskId, "retry-key-11"))
                .isInstanceOfSatisfying(OperatorTaskActionException.class,
                        e -> assertThat(e.status()).isEqualTo(409));
    }

    @Test
    void actionKeysAreScopedPerOperator() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PENDING_RESULT", 1, null);
        String secondOperator = "operator-3-" + UUID.randomUUID();
        insertUser(f.jdbc(), secondOperator, "OPERATOR");

        f.service().retry(f.operatorLogin(), taskId, "shared-key");
        var second = f.service().retry(secondOperator, taskId, "shared-key");

        // Одинаковый ключ разных операторов — разные области уникальности.
        assertThat(second.replayed()).isFalse();
        assertThat(actionKeys(f.jdbc(), taskId)).hasSize(2);
    }

    @Test
    void rejectedActionsLeaveNoPartialState() {
        Fixture f = fixture();
        UUID taskId = insertTaskWithQueue(f.jdbc(), f.initiatorId(), "PROCESSING_COMPLETED", 1, null);
        insertActualResult(f.jdbc(), taskId, "SUCCESS");
        OffsetDateTime updatedBefore = f.jdbc().queryForObject(
                "SELECT updated_at FROM delivery_queue WHERE business_task_id = ?", OffsetDateTime.class, taskId);

        assertThatThrownBy(() -> f.service().retry(f.operatorLogin(), taskId, "k"))
                .isInstanceOf(OperatorTaskActionException.class);
        assertThatThrownBy(() -> f.service().manualClose(f.operatorLogin(), taskId, "k", "Причина"))
                .isInstanceOf(OperatorTaskActionException.class);

        QueueRow queue = queueRow(f.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("PROCESSING_COMPLETED");
        assertThat(updatedBefore).isEqualTo(f.jdbc().queryForObject(
                "SELECT updated_at FROM delivery_queue WHERE business_task_id = ?", OffsetDateTime.class, taskId));
        assertThat(actionKeys(f.jdbc(), taskId)).isEmpty();
        assertThat(history(f.jdbc(), taskId)).isEmpty();
        assertThat(closureRow(f.jdbc(), taskId)).isNull();
    }
}
