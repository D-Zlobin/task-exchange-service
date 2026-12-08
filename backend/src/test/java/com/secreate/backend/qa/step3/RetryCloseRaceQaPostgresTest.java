package com.secreate.backend.qa.step3;

import com.secreate.backend.integration.delivery.DeliveryProcessor;
import com.secreate.backend.integration.delivery.FakeEmulatorServer;
import com.secreate.backend.operator.actions.OperatorTaskActionException;
import com.secreate.backend.operator.actions.OperatorTaskActionService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * П14.2–П14.5 на реальной PostgreSQL 16 и реальном HTTP к подменному
 * эмулятору: автоматический и ручной retry одного задания, параллельные
 * ручные retry с одинаковыми и разными ключами, встречная гонка retry/close
 * и параллельные закрытия. Production-сервисы собираются без mock-замен;
 * итоговое состояние обязано быть сериализуемым при любом чередовании:
 * без отправок после подтверждённого закрытия, дублей ключей и событий,
 * потерянных обновлений счётчика попыток.
 */
class RetryCloseRaceQaPostgresTest extends Step3QaPostgresTestBase {

    private static final Instant T0 = Instant.parse("2026-12-08T15:00:00Z");

    private record Env(DataSource dataSource, JdbcTemplate jdbc, TestClock clock, String operatorLogin,
                       UUID operatorId, UUID initiatorId) {
    }

    private Env env(JdbcTemplate jdbc, DataSource dataSource) {
        TestClock clock = new TestClock(T0);
        String operatorLogin = "qa-operator-" + UUID.randomUUID();
        UUID operatorId = insertUser(jdbc, operatorLogin, "OPERATOR");
        UUID initiatorId = insertUser(jdbc, "qa-initiator-" + UUID.randomUUID(), "INITIATOR");
        return new Env(dataSource, jdbc, clock, operatorLogin, operatorId, initiatorId);
    }

    @Test
    void automaticAndManualRetryRaceProduceSerializableOperations() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            for (int iteration = 0; iteration < 10; iteration++) {
                DataSource dataSource = dataSource();
                JdbcTemplate jdbc = jdbc(dataSource);
                Env env = env(jdbc, dataSource);
                // Задание ждёт автоматического повтора: PENDING_RETRY с созревшей попыткой.
                UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RETRY", 0, at(T0));
                DeliveryProcessor scheduler = deliveryProcessor(dataSource, fake.baseUrl(), env.clock(), 25);
                OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());
                String retryKey = "qa-auto-manual-" + UUID.randomUUID();
                int requestsBefore = fake.requestCount();
                long tasksBefore = countRows(jdbc, "tasks");

                List<Object> outcomes = runConcurrently(
                        () -> scheduler.processDue(),
                        () -> actions.retry(env.operatorLogin(), taskId, retryKey));

                // Ручной retry допустим в любом порядке: актуального успеха и закрытия нет.
                assertThat(outcomes.get(1)).as("итерация %s", iteration).isNull();

                List<OperationRow> operations = operations(jdbc, taskId);
                // Автоматическая отправка либо успела захватить запись до ручного retry (2 операции),
                // либо пропустила заблокированную/уже принятую запись (1 операция MANUAL_RETRY).
                assertThat(operations.size()).as("итерация %s", iteration).isIn(1, 2);
                for (int i = 0; i < operations.size(); i++) {
                    assertThat(operations.get(i).attemptNo()).isEqualTo(i + 1);
                }
                assertThat(operations.stream().map(OperationRow::operationId).distinct().count())
                        .isEqualTo(operations.size());
                assertThat(operations.stream().map(OperationRow::correlationId).distinct().count())
                        .isEqualTo(operations.size());
                OperationRow manual = operations.get(operations.size() - 1);
                assertThat(manual.trigger()).isEqualTo("MANUAL_RETRY");
                assertThat(manual.operatorId()).isEqualTo(env.operatorId());
                if (operations.size() == 2) {
                    assertThat(operations.get(0).trigger()).isEqualTo("SCHEDULER");
                    assertThat(operations.get(0).operatorId()).isNull();
                }
                // Одно бизнес-задание; физические операции различимы и журнал полон.
                assertThat(countRows(jdbc, "tasks")).isEqualTo(tasksBefore);
                assertThat(fake.requestCount() - requestsBefore).isEqualTo(operations.size());
                for (OperationRow operation : operations) {
                    assertThat(operation.responseStatus()).isEqualTo("ACCEPTED");
                }
                QueueRow queue = queueRow(jdbc, taskId);
                assertThat(queue.exchangeState()).isEqualTo("PENDING_RESULT");
                assertThat(queue.attemptCount()).isEqualTo(operations.size());
                assertThat(queue.pendingTrigger()).isNull();
                assertThat(acceptedAt(jdbc, taskId)).isNotNull();
                assertThat(actionKeys(jdbc, taskId)).hasSize(1);
                assertThat(historyEventTypes(jdbc, taskId).stream()
                        .filter("RETRY_REQUESTED"::equals).count()).isEqualTo(1);
                assertGlobalInvariants(jdbc);
            }
        }
    }

    @Test
    void parallelManualRetriesWithSameKeyProduceSingleOperation() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            Env env = env(jdbc, dataSource);
            UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RESULT", 0, null);
            OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());
            String key = "qa-same-key-" + UUID.randomUUID();
            int threads = 8;
            OperatorTaskActionService.ActionResult[] results = new OperatorTaskActionService.ActionResult[threads];
            ThrowingAction[] retries = new ThrowingAction[threads];
            for (int i = 0; i < threads; i++) {
                int index = i;
                retries[i] = () -> results[index] = actions.retry(env.operatorLogin(), taskId, key);
            }

            List<Object> outcomes = runConcurrently(retries);

            assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
            // Двойной клик: ровно одно применение, остальные — воспроизведение без изменений.
            assertThat(java.util.Arrays.stream(results).filter(r -> r != null && !r.replayed()).count())
                    .isEqualTo(1);
            assertThat(java.util.Arrays.stream(results).filter(OperatorTaskActionService.ActionResult::replayed)
                    .count()).isEqualTo(threads - 1);
            assertThat(fake.requestCount()).isEqualTo(1);
            List<OperationRow> operations = operations(jdbc, taskId);
            assertThat(operations).hasSize(1);
            assertThat(operations.get(0).trigger()).isEqualTo("MANUAL_RETRY");
            assertThat(actionKeys(jdbc, taskId)).hasSize(1);
            // Одно применение включает и реальную немедленную отправку с приёмом.
            assertThat(historyEventTypes(jdbc, taskId))
                    .containsExactly("RETRY_REQUESTED", "OPERATION_SENT", "ACCEPTED");
            assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PENDING_RESULT");
            assertGlobalInvariants(jdbc);
        }
    }

    @Test
    void parallelManualRetriesWithDistinctKeysProduceDistinctOperations() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            Env env = env(jdbc, dataSource);
            UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RESULT", 0, null);
            OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());
            int threads = 4;
            ThrowingAction[] retries = new ThrowingAction[threads];
            for (int i = 0; i < threads; i++) {
                String key = "qa-distinct-key-" + i + "-" + UUID.randomUUID();
                retries[i] = () -> actions.retry(env.operatorLogin(), taskId, key);
            }

            List<Object> outcomes = runConcurrently(retries);

            assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
            // Каждый намеренный retry — отдельная физическая операция с новым operation_id.
            assertThat(fake.requestCount()).isEqualTo(threads);
            List<OperationRow> operations = operations(jdbc, taskId);
            assertThat(operations).hasSize(threads);
            for (int i = 0; i < threads; i++) {
                assertThat(operations.get(i).attemptNo()).isEqualTo(i + 1);
                assertThat(operations.get(i).trigger()).isEqualTo("MANUAL_RETRY");
                assertThat(operations.get(i).operatorId()).isEqualTo(env.operatorId());
            }
            assertThat(operations.stream().map(OperationRow::operationId).distinct().count())
                    .isEqualTo(threads);
            assertThat(operations.stream().map(OperationRow::correlationId).distinct().count())
                    .isEqualTo(threads);
            assertThat(actionKeys(jdbc, taskId)).hasSize(threads);
            // Каждый намеренный retry — событие действия и реальная отправка с приёмом;
            // сериализация на блокировках даёт упорядоченные тройки событий.
            List<String> eventTypes = historyEventTypes(jdbc, taskId);
            assertThat(eventTypes).hasSize(threads * 3);
            assertThat(eventTypes.stream().filter("RETRY_REQUESTED"::equals).count()).isEqualTo(threads);
            assertThat(eventTypes.stream().filter("OPERATION_SENT"::equals).count()).isEqualTo(threads);
            assertThat(eventTypes.stream().filter("ACCEPTED"::equals).count()).isEqualTo(threads);
            QueueRow queue = queueRow(jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_RESULT");
            assertThat(queue.attemptCount()).isEqualTo(threads);
            assertGlobalInvariants(jdbc);
        }
    }

    @Test
    void retryVsCloseRaceNeverSendsAfterConfirmedClose() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            for (int iteration = 0; iteration < 15; iteration++) {
                DataSource dataSource = dataSource();
                JdbcTemplate jdbc = jdbc(dataSource);
                Env env = env(jdbc, dataSource);
                UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RESULT", 0, null);
                OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());
                String retryKey = "qa-race-retry-" + UUID.randomUUID();
                String closeKey = "qa-race-close-" + UUID.randomUUID();
                int requestsBefore = fake.requestCount();

                List<Object> outcomes = runConcurrently(
                        () -> actions.retry(env.operatorLogin(), taskId, retryKey),
                        () -> actions.manualClose(env.operatorLogin(), taskId, closeKey, "Гонка retry и close"));

                // Закрытие подтверждается в любом порядке; retry либо успел до него,
                // либо отклонён как недопустимый переход закрытого задания.
                assertThat(outcomes.get(1)).as("итерация %s", iteration).isNull();
                if (outcomes.get(0) != null) {
                    assertThat(outcomes.get(0)).isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });
                }
                QueueRow queue = queueRow(jdbc, taskId);
                assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
                assertThat(queue.nextAttemptAt()).isNull();
                assertThat(queue.pendingTrigger()).isNull();
                assertThat(queue.pendingOperatorId()).isNull();
                assertThat(closureRow(jdbc, taskId)).isNotNull();

                // После подтверждённого закрытия ни планировщик, ни новые ручные
                // действия не порождают отправок: тики и сдвиг часов ничего не меняют.
                // Каждый HTTP-запрос гонки соответствует ровно одной журнальной операции.
                assertThat(operations(jdbc, taskId)).hasSize(fake.requestCount() - requestsBefore);
                int requestsAfterClose = fake.requestCount();
                DeliveryProcessor scheduler = deliveryProcessor(dataSource, fake.baseUrl(), env.clock(), 25);
                env.clock().advance(Duration.ofMinutes(10));
                assertThat(scheduler.processDue()).isZero();
                env.clock().advance(Duration.ofMinutes(10));
                assertThat(scheduler.processDue()).isZero();
                assertThat(fake.requestCount()).isEqualTo(requestsAfterClose);
                assertThat(historyEventTypes(jdbc, taskId).stream()
                        .filter("MANUALLY_CLOSED"::equals).count()).isEqualTo(1);
                assertGlobalInvariants(jdbc);
            }
        }
    }

    @Test
    void concurrentClosesWithSameReasonProduceSingleClosure() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            Env env = env(jdbc, dataSource);
            UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RESULT", 0, null);
            OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());
            String sharedKey = "qa-close-shared-" + UUID.randomUUID();

            // Четыре повтора одного ключа и четыре намеренно новых ключа с той же причиной.
            ThrowingAction[] closes = new ThrowingAction[8];
            for (int i = 0; i < 4; i++) {
                closes[i] = () -> actions.manualClose(env.operatorLogin(), taskId, sharedKey, "Причина гонки");
                String distinctKey = "qa-close-distinct-" + i + "-" + UUID.randomUUID();
                closes[4 + i] = () -> actions.manualClose(env.operatorLogin(), taskId, distinctKey, "Причина гонки");
            }

            List<Object> outcomes = runConcurrently(closes);

            assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
            ClosureRow closure = closureRow(jdbc, taskId);
            assertThat(closure).isNotNull();
            assertThat(closure.reason()).isEqualTo("Причина гонки");
            assertThat(closure.closedBy()).isEqualTo(env.operatorId());
            // Одно событие и один расход ключа независимо от числа параллельных запросов.
            assertThat(historyEventTypes(jdbc, taskId)).containsExactly("MANUALLY_CLOSED");
            assertThat(actionKeys(jdbc, taskId)).hasSize(1);
            assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(fake.requestCount()).isZero();
            assertGlobalInvariants(jdbc);
        }
    }

    @Test
    void concurrentClosesWithDifferentReasonsHaveExactlyOneWinner() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            for (int iteration = 0; iteration < 5; iteration++) {
                DataSource dataSource = dataSource();
                JdbcTemplate jdbc = jdbc(dataSource);
                Env env = env(jdbc, dataSource);
                UUID taskId = insertTaskWithQueue(jdbc, env.initiatorId(), "PENDING_RESULT", 0, null);
                OperatorTaskActionService actions = actionService(dataSource, env.clock(), fake.baseUrl());

                List<Object> outcomes = runConcurrently(
                        () -> actions.manualClose(env.operatorLogin(), taskId,
                                "qa-reason-a-" + UUID.randomUUID(), "Причина А"),
                        () -> actions.manualClose(env.operatorLogin(), taskId,
                                "qa-reason-b-" + UUID.randomUUID(), "Причина Б"));

                List<Object> failures = outcomes.stream().filter(java.util.Objects::nonNull).toList();
                assertThat(failures).as("итерация %s", iteration).hasSize(1);
                assertThat(failures.get(0)).isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo("CONFLICT");
                });
                ClosureRow closure = closureRow(jdbc, taskId);
                assertThat(closure.reason()).isIn("Причина А", "Причина Б");
                assertThat(historyEventTypes(jdbc, taskId)).containsExactly("MANUALLY_CLOSED");
                assertThat(actionKeys(jdbc, taskId)).hasSize(1);
                assertGlobalInvariants(jdbc);
            }
        }
    }
}
