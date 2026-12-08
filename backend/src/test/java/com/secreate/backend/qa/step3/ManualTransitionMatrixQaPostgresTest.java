package com.secreate.backend.qa.step3;

import com.secreate.backend.integration.delivery.DeliveryProcessor;
import com.secreate.backend.integration.delivery.FakeEmulatorServer;
import com.secreate.backend.integration.reconciliation.FakeReconciliationServer;
import com.secreate.backend.integration.reconciliation.ReconciliationRunner;
import com.secreate.backend.integration.reconciliation.ReconciliationRunView;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.operator.actions.OperatorTaskActionException;
import com.secreate.backend.operator.actions.OperatorTaskActionService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Серверные части П10 и П11 на реальной PostgreSQL 16 и реальном HTTP:
 * обязательность причины закрытия, идемпотентные повторы close/retry,
 * конфликт другой причины без переписывания первого закрытия, запрет
 * retry/close после закрытия и при актуальном успехе, пересчёт доступности
 * действий после актуальной ошибки исполнения и поздние результаты после
 * закрытия с сохранением истории. Ожидания заданы спецификацией
 * (docs/spec/02-domain-rules.md, docs/spec/06-acceptance-tests.md), а не
 * реализацией.
 */
class ManualTransitionMatrixQaPostgresTest extends Step3QaPostgresTestBase {

    private static final Instant T0 = Instant.parse("2026-12-08T17:00:00Z");
    private static final OffsetDateTime T1 = at(Instant.parse("2026-12-08T16:00:00Z"));
    private static final OffsetDateTime T2 = at(Instant.parse("2026-12-08T16:30:00Z"));

    private record Env(DataSource dataSource, JdbcTemplate jdbc, TestClock clock, String operatorLogin,
                       UUID operatorId, UUID initiatorId, OperatorTaskActionService actions,
                       ResultProcessingService results, FakeEmulatorServer fake) {
    }

    private Env env(FakeEmulatorServer fake) {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        TestClock clock = new TestClock(T0);
        String operatorLogin = "qa-matrix-op-" + UUID.randomUUID();
        UUID operatorId = insertUser(jdbc, operatorLogin, "OPERATOR");
        UUID initiatorId = insertUser(jdbc, "qa-matrix-init-" + UUID.randomUUID(), "INITIATOR");
        return new Env(dataSource, jdbc, clock, operatorLogin, operatorId, initiatorId,
                actionService(dataSource, clock, fake.baseUrl()), resultService(dataSource, clock), fake);
    }

    /** Задание, реально доставленное планировщиком: приём подтверждён, обмен ждёт результат. */
    private UUID deliveredTask(Env env) {
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_SEND", 0, null);
        DeliveryProcessor scheduler = deliveryProcessor(env.dataSource(), env.fake().baseUrl(), env.clock(), 25);
        assertThat(scheduler.processDue()).isEqualTo(1);
        assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("PENDING_RESULT");
        assertThat(acceptedAt(env.jdbc(), taskId)).isNotNull();
        return taskId;
    }

    @Test
    void closeWithoutValidReasonRejectedAndKeyNotConsumed() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            String key = "qa-close-validation-" + UUID.randomUUID();

            for (String invalid : new String[]{null, "", "   ", "x".repeat(1001)}) {
                assertThatThrownBy(() -> env.actions().manualClose(env.operatorLogin(), taskId, key, invalid))
                        .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                            assertThat(e.status()).isEqualTo(400);
                            assertThat(e.code()).isEqualTo("VALIDATION_ERROR");
                        });
            }
            // Отказ валидации не расходует ключ и не меняет состояние.
            assertThat(closureRow(env.jdbc(), taskId)).isNull();
            assertThat(actionKeys(env.jdbc(), taskId)).isEmpty();
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("PENDING_RESULT");

            OperatorTaskActionService.ActionResult applied = env.actions()
                    .manualClose(env.operatorLogin(), taskId, key, "Причина после исправления");
            assertThat(applied.replayed()).isFalse();
            assertThat(closureRow(env.jdbc(), taskId).reason()).isEqualTo("Причина после исправления");
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void closeReplaySameKeyKeepsSingleEventEvenWithCosmeticReasonDifference() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            String key = "qa-close-replay-" + UUID.randomUUID();

            assertThat(env.actions().manualClose(env.operatorLogin(), taskId, key, "Причина Гонки").replayed())
                    .isFalse();
            // Тот же ключ и та же каноническая причина (регистр/пробелы не значимы) — воспроизведение.
            assertThat(env.actions().manualClose(env.operatorLogin(), taskId, key, "  причина   гонки ").replayed())
                    .isTrue();

            assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
            assertThat(historyEventTypes(env.jdbc(), taskId).stream()
                    .filter("MANUALLY_CLOSED"::equals).count()).isEqualTo(1);
            assertThat(closureRow(env.jdbc(), taskId).reason()).isEqualTo("Причина Гонки");
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void closeWithNewKeySameReasonReturnsCurrentStateWithoutNewEvent() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);

            env.actions().manualClose(env.operatorLogin(), taskId, "qa-close-first-" + UUID.randomUUID(),
                    "Единственная причина");
            ClosureRow first = closureRow(env.jdbc(), taskId);

            OperatorTaskActionService.ActionResult replayed = env.actions().manualClose(
                    env.operatorLogin(), taskId, "qa-close-second-" + UUID.randomUUID(), "Единственная причина");

            assertThat(replayed.replayed()).isTrue();
            // Повтор с новым ключом не создаёт ни события, ни записи ключа, не переписывает закрытие.
            assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
            assertThat(historyEventTypes(env.jdbc(), taskId).stream()
                    .filter("MANUALLY_CLOSED"::equals).count()).isEqualTo(1);
            assertThat(closureRow(env.jdbc(), taskId)).isEqualTo(first);
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void closeWithDifferentReasonAfterCloseConflictsAndPreservesFirst() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            String firstKey = "qa-close-keep-" + UUID.randomUUID();
            env.actions().manualClose(env.operatorLogin(), taskId, firstKey, "Первая причина");
            ClosureRow first = closureRow(env.jdbc(), taskId);

            assertThatThrownBy(() -> env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-other-" + UUID.randomUUID(), "Другая причина"))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("CONFLICT");
                    });

            // Первая причина, автор и время не переписываются; новых событий и ключей нет.
            assertThat(closureRow(env.jdbc(), taskId)).isEqualTo(first);
            assertThat(closureRow(env.jdbc(), taskId).reason()).isEqualTo("Первая причина");
            assertThat(closureRow(env.jdbc(), taskId).closedBy()).isEqualTo(env.operatorId());
            assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
            assertThat(historyEventTypes(env.jdbc(), taskId).stream()
                    .filter("MANUALLY_CLOSED"::equals).count()).isEqualTo(1);

            // Повтор первого закрытия с исходным ключом по-прежнему воспроизводится.
            assertThat(env.actions().manualClose(env.operatorLogin(), taskId, firstKey, "Первая причина")
                    .replayed()).isTrue();
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void sameCloseKeyWithDifferentReasonIsIdempotencyConflict() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            String key = "qa-close-idem-" + UUID.randomUUID();
            env.actions().manualClose(env.operatorLogin(), taskId, key, "Исходная причина");

            assertThatThrownBy(() -> env.actions().manualClose(env.operatorLogin(), taskId, key, "Иная причина"))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
                    });
            assertThat(closureRow(env.jdbc(), taskId).reason()).isEqualTo("Исходная причина");
            assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void retryAfterCloseDeniedWithoutSend() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-before-retry-" + UUID.randomUUID(), "Закрыто до retry");
            int requestsAfterClose = fake.requestCount();

            assertThatThrownBy(() -> env.actions().retry(env.operatorLogin(), taskId,
                    "qa-retry-after-close-" + UUID.randomUUID()))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });

            // Закрытое задание не переоткрывается: ни отправок, ни ключей, ни событий retry.
            assertThat(fake.requestCount()).isEqualTo(requestsAfterClose);
            assertThat(operations(env.jdbc(), taskId)).hasSize(1);
            assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
            assertThat(historyEventTypes(env.jdbc(), taskId))
                    .containsExactly("OPERATION_SENT", "ACCEPTED", "MANUALLY_CLOSED");
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void actualSuccessForbidsRetryAndCloseWhileActual() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            ResultProcessingService.Acceptance accepted = env.results().receive(
                    successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1));
            assertThat(accepted.accepted()).isTrue();
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");

            assertThatThrownBy(() -> env.actions().retry(env.operatorLogin(), taskId,
                    "qa-retry-success-" + UUID.randomUUID()))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });
            assertThatThrownBy(() -> env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-success-" + UUID.randomUUID(), "Попытка закрыть успешное"))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });

            // Отказы не расходуют ключи и не меняют состояние.
            assertThat(actionKeys(env.jdbc(), taskId)).isEmpty();
            assertThat(closureRow(env.jdbc(), taskId)).isNull();
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void actualFailureAfterSuccessRecomputesActionAvailability() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            OffsetDateTime acceptedAt = acceptedAt(env.jdbc(), taskId);

            // Актуальный успех запрещает действия.
            env.results().receive(successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T2));
            assertThatThrownBy(() -> env.actions().retry(env.operatorLogin(), taskId,
                    "qa-retry-before-failure-" + UUID.randomUUID()))
                    .isInstanceOf(OperatorTaskActionException.class);

            // Более позднее получение ошибки исполнения с более ранним occurred_at
            // заменяет актуальный исход: порядок получения важнее occurred_at.
            UUID failureResultId = UUID.randomUUID();
            ResultProcessingService.Acceptance failure = env.results().receive(
                    failureMessage(failureResultId, taskId, UUID.randomUUID(), 2, T1, "Внешняя ошибка исполнения"));
            assertThat(failure.accepted()).isTrue();
            List<ReceiptRow> receipts = receipts(env.jdbc(), taskId);
            assertThat(receipts).hasSize(2);
            assertThat(latestResultPointer(env.jdbc(), taskId)).isEqualTo(receipts.get(1).id());
            assertThat(receipts.get(1).outcome()).isEqualTo("FAILURE");
            assertThat(receipts.get(1).occurredAt()).isBefore(receipts.get(0).occurredAt());

            // Действия пересчитаны по актуальной ошибке: retry разрешён и реально отправляет.
            // Часы сдвинуты, чтобы перезапись accepted_at повторным приёмом была видна.
            env.clock().advance(java.time.Duration.ofMinutes(5));
            String retryKey = "qa-retry-after-failure-" + UUID.randomUUID();
            int requestsBefore = fake.requestCount();
            assertThat(env.actions().retry(env.operatorLogin(), taskId, retryKey).replayed()).isFalse();
            assertThat(fake.requestCount()).isEqualTo(requestsBefore + 1);
            List<OperationRow> operations = operations(env.jdbc(), taskId);
            assertThat(operations).hasSize(2);
            assertThat(operations.get(1).trigger()).isEqualTo("MANUAL_RETRY");
            assertThat(operations.get(1).operatorId()).isEqualTo(env.operatorId());
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("PENDING_RESULT");

            // И close разрешён, пока актуальный исход — ошибка исполнения.
            env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-after-failure-" + UUID.randomUUID(), "Актуальная ошибка исполнения");
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");

            // Зелёный приём не откатывается техническими событиями и закрытием.
            assertThat(acceptedAt(env.jdbc(), taskId)).isEqualTo(acceptedAt);
            // Фактическое состояние остаётся ошибкой исполнения; закрытие не подделывает успех.
            List<ReceiptRow> finalReceipts = receipts(env.jdbc(), taskId);
            assertThat(finalReceipts.get(finalReceipts.size() - 1).outcome()).isEqualTo("FAILURE");
            assertThat(latestResultPointer(env.jdbc(), taskId))
                    .isEqualTo(finalReceipts.get(finalReceipts.size() - 1).id());
            // Повтор прежнего retry с тем же ключом — воспроизведение, а не конфликт с закрытием.
            assertThat(env.actions().retry(env.operatorLogin(), taskId, retryKey).replayed()).isTrue();
            assertThat(historyEventTypes(env.jdbc(), taskId)).containsExactly(
                    "OPERATION_SENT", "ACCEPTED", "RESULT_RECEIVED", "RESULT_RECEIVED",
                    "RETRY_REQUESTED", "OPERATION_SENT", "ACCEPTED", "MANUALLY_CLOSED");
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void lateSuccessAfterCloseAcceptedAndHistoryPreserved() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            OffsetDateTime acceptedAt = acceptedAt(env.jdbc(), taskId);
            env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-late-" + UUID.randomUUID(), "Нет результата в срок");

            // П10.8: до позднего результата фактическое исполнение не подтверждено.
            assertThat(latestResultPointer(env.jdbc(), taskId)).isNull();
            assertThat(acceptedAt(env.jdbc(), taskId)).isEqualTo(acceptedAt);

            // П11.2–3: поздний успешный callback принимается после закрытия.
            UUID lateResultId = UUID.randomUUID();
            ResultProcessingService.Acceptance late = env.results().receive(
                    successMessage(lateResultId, taskId, UUID.randomUUID(), 1, T1));
            assertThat(late.accepted()).isTrue();

            // Фактическое состояние успешно, ручное закрытие и его история сохранены.
            List<ReceiptRow> receipts = receipts(env.jdbc(), taskId);
            assertThat(receipts).hasSize(1);
            assertThat(receipts.get(0).resultId()).isEqualTo(lateResultId);
            assertThat(latestResultPointer(env.jdbc(), taskId)).isEqualTo(receipts.get(0).id());
            QueueRow queue = queueRow(env.jdbc(), taskId);
            assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(queue.nextAttemptAt()).isNull();
            ClosureRow closure = closureRow(env.jdbc(), taskId);
            assertThat(closure.reason()).isEqualTo("Нет результата в срок");
            assertThat(closure.closedBy()).isEqualTo(env.operatorId());
            assertThat(historyEventTypes(env.jdbc(), taskId))
                    .containsExactly("OPERATION_SENT", "ACCEPTED", "MANUALLY_CLOSED", "RESULT_RECEIVED");
            // Закрытое задание не переоткрывается даже успешным результатом.
            assertThatThrownBy(() -> env.actions().retry(env.operatorLogin(), taskId,
                    "qa-retry-late-" + UUID.randomUUID()))
                    .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });
            assertThat(fake.requestCount()).isEqualTo(1);
            assertGlobalInvariants(env.jdbc());
        }
    }

    @Test
    void lateResultViaReconciliationAfterCloseRecovered() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE);
             FakeReconciliationServer reconServer = FakeReconciliationServer.start()) {
            Env env = env(fake);
            UUID taskId = deliveredTask(env);
            env.actions().manualClose(env.operatorLogin(), taskId,
                    "qa-close-recon-" + UUID.randomUUID(), "Закрыто до сверки");
            UUID resultId = UUID.randomUUID();
            reconServer.respondWithJournal(List.of(new FakeReconciliationServer.JournalItem(1,
                    successMessage(resultId, taskId, UUID.randomUUID(), 1, T1))));

            ReconciliationRunView run = reconciliationRunner(env.dataSource(), reconServer.baseUrl(), env.clock())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(run.status()).isEqualTo("COMPLETED");
            assertThat(run.fetchedResults()).isEqualTo(1);
            assertThat(run.discrepancies()).hasSize(1);
            // Поздний результат восстановлен сверкой без новых отправок; закрытие не отменено.
            List<ReceiptRow> receipts = receipts(env.jdbc(), taskId);
            assertThat(receipts).hasSize(1);
            assertThat(receipts.get(0).source()).isEqualTo("RECONCILIATION");
            assertThat(latestResultPointer(env.jdbc(), taskId)).isEqualTo(receipts.get(0).id());
            assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(closureRow(env.jdbc(), taskId)).isNotNull();
            assertThat(historyEventTypes(env.jdbc(), taskId))
                    .containsExactly("OPERATION_SENT", "ACCEPTED", "MANUALLY_CLOSED", "RESULT_RECOVERED");
            assertThat(fake.requestCount()).isEqualTo(1);
            assertGlobalInvariants(env.jdbc());
        }
    }
}
