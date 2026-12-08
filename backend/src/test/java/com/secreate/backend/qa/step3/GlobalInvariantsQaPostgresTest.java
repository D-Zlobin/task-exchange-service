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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * П14.7 на реальной PostgreSQL 16 и реальном HTTP: смешанная конкурентная
 * нагрузка шага 3 — тики планировщика, ручные retry и close, callback и две
 * сверки одновременно над общим набором заданий. Детерминированные итоги
 * (состав получений, закрытия, курсор) проверяются точно; всё, что зависит
 * от чередования, проверяется инвариантами сериализуемого состояния:
 * отсутствие lost update, дублей заданий, отправок после закрытия и
 * невозможных состояний.
 */
class GlobalInvariantsQaPostgresTest extends Step3QaPostgresTestBase {

    private static final Instant T0 = Instant.parse("2026-12-08T18:00:00Z");
    private static final OffsetDateTime OCCURRED = at(Instant.parse("2026-12-08T17:30:00Z"));

    @Test
    void mixedConcurrentLoadKeepsSerializableState() throws Exception {
        try (FakeEmulatorServer deliveryServer =
                     FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE);
             FakeReconciliationServer reconServer = FakeReconciliationServer.start()) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            TestClock clock = new TestClock(T0);
            UUID initiatorId = insertUser(jdbc, "qa-load-init-" + UUID.randomUUID(), "INITIATOR");
            String operator1 = "qa-load-op1-" + UUID.randomUUID();
            String operator2 = "qa-load-op2-" + UUID.randomUUID();
            UUID operator1Id = insertUser(jdbc, operator1, "OPERATOR");
            UUID operator2Id = insertUser(jdbc, operator2, "OPERATOR");
            OperatorTaskActionService actions = actionService(dataSource, clock, deliveryServer.baseUrl());
            ResultProcessingService results = resultService(dataSource, clock);
            ReconciliationRunner runner = reconciliationRunner(dataSource, reconServer.baseUrl(), clock);
            DeliveryProcessor scheduler1 = deliveryProcessor(dataSource, deliveryServer.baseUrl(), clock, 25);
            DeliveryProcessor scheduler2 = deliveryProcessor(dataSource, deliveryServer.baseUrl(), clock, 25);

            // Восемь заданий в разных состояниях обмена.
            UUID[] tasks = new UUID[8];
            tasks[0] = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RETRY", 0, at(T0));
            tasks[1] = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RETRY", 0, at(T0));
            for (int i = 2; i < 8; i++) {
                tasks[i] = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
            }

            // Внешний журнал: успешные результаты заданий 0..3 без callback (кроме гонки по заданию 2).
            String sharedMessageTask2 = successMessage(UUID.randomUUID(), tasks[2], UUID.randomUUID(), 3, OCCURRED);
            List<FakeReconciliationServer.JournalItem> journal = new ArrayList<>();
            journal.add(new FakeReconciliationServer.JournalItem(1,
                    successMessage(UUID.randomUUID(), tasks[0], UUID.randomUUID(), 1, OCCURRED)));
            journal.add(new FakeReconciliationServer.JournalItem(2,
                    successMessage(UUID.randomUUID(), tasks[1], UUID.randomUUID(), 2, OCCURRED)));
            journal.add(new FakeReconciliationServer.JournalItem(3, sharedMessageTask2));
            journal.add(new FakeReconciliationServer.JournalItem(4,
                    successMessage(UUID.randomUUID(), tasks[3], UUID.randomUUID(), 4, OCCURRED)));
            reconServer.respondWithJournal(journal);
            // Замедленная выборка расширяет окно гонок каналов.
            reconServer.delayMs(150);

            String failureTask6 = failureMessage(UUID.randomUUID(), tasks[6], UUID.randomUUID(), 5, OCCURRED,
                    "Ошибка исполнения под нагрузкой");
            ReconciliationRunView[] scheduledRun = new ReconciliationRunView[1];
            ReconciliationRunView[] manualRun = new ReconciliationRunView[1];
            ResultProcessingService.Acceptance[] callbackTask2 = new ResultProcessingService.Acceptance[1];
            ResultProcessingService.Acceptance[] callbackTask6 = new ResultProcessingService.Acceptance[1];

            List<Object> outcomes = runConcurrently(
                    () -> scheduler1.processDue(),
                    () -> scheduler2.processDue(),
                    () -> actions.retry(operator1, tasks[0], "qa-load-retry-0-" + UUID.randomUUID()),
                    () -> actions.retry(operator2, tasks[1], "qa-load-retry-1-" + UUID.randomUUID()),
                    () -> actions.retry(operator1, tasks[6], "qa-load-retry-6-" + UUID.randomUUID()),
                    () -> actions.manualClose(operator1, tasks[4],
                            "qa-load-close-4-" + UUID.randomUUID(), "Закрыто под нагрузкой 4"),
                    () -> actions.manualClose(operator2, tasks[5],
                            "qa-load-close-5-" + UUID.randomUUID(), "Закрыто под нагрузкой 5"),
                    () -> actions.retry(operator1, tasks[7], "qa-load-retry-7-" + UUID.randomUUID()),
                    () -> actions.manualClose(operator2, tasks[7],
                            "qa-load-close-7-" + UUID.randomUUID(), "Гонка retry и close под нагрузкой"),
                    () -> callbackTask2[0] = results.receive(sharedMessageTask2),
                    () -> callbackTask6[0] = results.receive(failureTask6),
                    () -> scheduledRun[0] = runner.run(ReconciliationRunner.Mode.SCHEDULED, null),
                    () -> manualRun[0] = runner.run(ReconciliationRunner.Mode.MANUAL, operator2Id));

            // Единственные допустимые отказы — проигрыш retry гонке с закрытием
            // или с уже восстановленным актуальным успехом.
            for (Object outcome : outcomes) {
                if (outcome != null) {
                    assertThat(outcome).isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });
                }
            }
            assertThat(callbackTask2[0].accepted()).isTrue();
            assertThat(callbackTask6[0].accepted()).isTrue();

            // Детерминированные итоги: задания и пользователи не задублированы.
            assertThat(countRows(jdbc, "tasks")).isEqualTo(8);
            assertThat(countRows(jdbc, "users")).isEqualTo(3);

            // Обе сверки завершились; курсор прошёл весь журнал ровно один раз суммарно.
            assertThat(scheduledRun[0].status()).isEqualTo("COMPLETED");
            assertThat(manualRun[0].status()).isEqualTo("COMPLETED");
            assertThat(cursorValue(jdbc)).isEqualTo(4);
            List<RunRow> runs = runs(jdbc);
            assertThat(runs).hasSize(2);
            assertThat(runs.stream().mapToInt(RunRow::fetchedCount).sum()).isEqualTo(4);
            assertThat(runs.stream().mapToInt(RunRow::insertedCount).sum()
                    + runs.stream().mapToInt(RunRow::duplicateCount).sum()).isEqualTo(4);
            // Задания 0, 1 и 3 восстановлены сверкой с расхождениями в любом чередовании.
            int inserted = runs.stream().mapToInt(RunRow::insertedCount).sum();
            assertThat(inserted).isBetween(3, 4);
            assertThat(runs.stream().mapToInt(RunRow::findingCount).sum()).isEqualTo(inserted);

            // Состав получений не зависит от чередования каналов.
            assertThat(receipts(jdbc, tasks[0])).hasSize(1);
            assertThat(receipts(jdbc, tasks[1])).hasSize(1);
            assertThat(receipts(jdbc, tasks[2])).hasSize(2);
            assertThat(receipts(jdbc, tasks[3])).hasSize(1);
            assertThat(receipts(jdbc, tasks[4])).isEmpty();
            assertThat(receipts(jdbc, tasks[5])).isEmpty();
            assertThat(receipts(jdbc, tasks[6])).hasSize(1);
            assertThat(receipts(jdbc, tasks[7])).isEmpty();
            assertThat(receipts(jdbc, tasks[2]).stream().map(ReceiptRow::source))
                    .containsExactlyInAnyOrder("CALLBACK", "RECONCILIATION");
            assertThat(receipts(jdbc, tasks[6]).get(0).outcome()).isEqualTo("FAILURE");

            // Закрытия применились к заданиям 4, 5 и 7 ровно по одному разу.
            for (int i : new int[]{4, 5, 7}) {
                assertThat(closureRow(jdbc, tasks[i])).isNotNull();
                assertThat(queueRow(jdbc, tasks[i]).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            }
            assertThat(countRows(jdbc, "manual_closures")).isEqualTo(3);

            // Ручной retry задания 6 допустим при любом чередовании (актуальный исход не успех).
            List<OperationRow> task6Operations = operations(jdbc, tasks[6]);
            assertThat(task6Operations).hasSize(1);
            assertThat(task6Operations.get(0).trigger()).isEqualTo("MANUAL_RETRY");
            assertThat(task6Operations.get(0).operatorId()).isEqualTo(operator1Id);

            // Каждый физический запрос к эмулятору имеет журнальную операцию и наоборот.
            assertThat(countRows(jdbc, "delivery_operations")).isEqualTo(deliveryServer.requestCount());
            // Каждая операция имеет собственный correlation ID.
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM (SELECT correlation_id FROM delivery_operations "
                            + "GROUP BY correlation_id HAVING count(*) > 1) d", Long.class)).isZero();

            assertGlobalInvariants(jdbc);
        }
    }
}
