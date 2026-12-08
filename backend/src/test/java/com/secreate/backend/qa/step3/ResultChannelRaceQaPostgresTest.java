package com.secreate.backend.qa.step3;

import com.secreate.backend.integration.reconciliation.FakeReconciliationServer;
import com.secreate.backend.integration.reconciliation.ReconciliationRunner;
import com.secreate.backend.integration.reconciliation.ReconciliationRunView;
import com.secreate.backend.integration.results.ResultProcessingService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * П14.6–П14.7 и серверная часть П13 на реальной PostgreSQL 16 и реальном
 * HTTP: одновременная обработка одного результата callback-каналом и
 * сверкой, параллельные дубли callback, восстановление пропущенного
 * callback ручной сверкой без действий владельца. Оба канала используют
 * единый production-обработчик; проверяется отсутствие lost update
 * указателя актуальности, сохранение всех получений и сериализуемость
 * итогового состояния при любом чередовании каналов.
 */
class ResultChannelRaceQaPostgresTest extends Step3QaPostgresTestBase {

    private static final Instant T0 = Instant.parse("2026-12-08T16:00:00Z");
    private static final OffsetDateTime OCCURRED = at(Instant.parse("2026-12-08T15:30:00Z"));

    @Test
    void concurrentCallbackAndReconciliationOfSameResultKeepSingleActualState() throws Exception {
        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            UUID initiatorId = insertUser(jdbc, "qa-chan-init-" + UUID.randomUUID(), "INITIATOR");
            TestClock clock = new TestClock(T0);
            ResultProcessingService results = resultService(dataSource, clock);
            ReconciliationRunner runner = reconciliationRunner(dataSource, server.baseUrl(), clock);

            for (int iteration = 0; iteration < 10; iteration++) {
                UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
                UUID resultId = UUID.randomUUID();
                long sequence = iteration + 1L;
                String message = successMessage(resultId, taskId, UUID.randomUUID(), sequence, OCCURRED);
                // Курсор монотонно растёт между итерациями: страница содержит только
                // сообщение текущей итерации, прежние sequence уже позади курсора.
                server.respondWithJournal(List.of(new FakeReconciliationServer.JournalItem(sequence, message)));

                ResultProcessingService.Acceptance[] callback = new ResultProcessingService.Acceptance[1];
                ReconciliationRunView[] run = new ReconciliationRunView[1];
                List<Object> outcomes = runConcurrently(
                        () -> callback[0] = results.receive(message),
                        () -> run[0] = runner.run(ReconciliationRunner.Mode.SCHEDULED, null));

                assertThat(outcomes).as("итерация %s", iteration).allSatisfy(
                        outcome -> assertThat(outcome).isNull());
                assertThat(callback[0].accepted()).as("итерация %s", iteration).isTrue();
                assertThat(run[0].status()).isEqualTo("COMPLETED");
                assertThat(run[0].cursor()).isEqualTo(Long.toString(sequence));

                // Оба канала сохранили своё получение; дубли не отбрасываются.
                List<ReceiptRow> receipts = receipts(jdbc, taskId);
                assertThat(receipts).as("итерация %s", iteration).hasSize(2);
                assertThat(receipts.stream().map(ReceiptRow::source))
                        .containsExactlyInAnyOrder("CALLBACK", "RECONCILIATION");
                assertThat(receipts.stream().map(ReceiptRow::receiveSequence).distinct().count()).isEqualTo(2);
                assertThat(receipts).allSatisfy(receipt -> {
                    assertThat(receipt.resultId()).isEqualTo(resultId);
                    assertThat(receipt.outcome()).isEqualTo("SUCCESS");
                });
                // Нет lost update: актуально последнее по порядку получения сообщение.
                ReceiptRow last = receipts.get(receipts.size() - 1);
                assertThat(latestResultPointer(jdbc, taskId)).isEqualTo(last.id());
                assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");

                // Статистика запуска согласована с исходом гонки: восстановление
                // (с расхождением) либо дубль уже принятого callback результата.
                RunRow runRow = runById(jdbc, run[0].runId());
                assertThat(runRow.status()).isEqualTo("COMPLETED");
                assertThat(runRow.fetchedCount()).isEqualTo(1);
                assertThat(runRow.insertedCount() + runRow.duplicateCount()).isEqualTo(1);
                assertThat(runRow.findingCount()).isEqualTo(runRow.insertedCount());
                assertThat(findingsCount(jdbc, run[0].runId())).isEqualTo(runRow.findingCount());
                assertThat(cursorValue(jdbc)).isEqualTo(sequence);

                // История хранит оба получения независимо от порядка каналов.
                List<String> resultEvents = historyEventTypes(jdbc, taskId).stream()
                        .filter(type -> type.startsWith("RESULT_")).toList();
                assertThat(resultEvents).hasSize(2)
                        .allSatisfy(type -> assertThat(type)
                                .isIn("RESULT_RECEIVED", "RESULT_RECOVERED"));
                assertGlobalInvariants(jdbc);
            }
        }
    }

    @Test
    void parallelDuplicateCallbacksAreAllStoredWithoutLostUpdate() throws Exception {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        UUID initiatorId = insertUser(jdbc, "qa-dup-init-" + UUID.randomUUID(), "INITIATOR");
        UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
        ResultProcessingService results = resultService(dataSource, new TestClock(T0));
        String message = successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 7, OCCURRED);

        int threads = 6;
        List<Object> outcomes = runConcurrently(repeat(() -> {
            ResultProcessingService.Acceptance acceptance = results.receive(message);
            if (!acceptance.accepted()) {
                throw new IllegalStateException("Дубль callback отклонён: " + acceptance.errorCode());
            }
        }, threads));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        // Каждое фактическое получение — отдельная запись; монотонный порядок БД.
        List<ReceiptRow> receipts = receipts(jdbc, taskId);
        assertThat(receipts).hasSize(threads);
        assertThat(receipts.stream().map(ReceiptRow::receiveSequence).distinct().count()).isEqualTo(threads);
        ReceiptRow last = receipts.get(receipts.size() - 1);
        assertThat(latestResultPointer(jdbc, taskId)).isEqualTo(last.id());
        assertThat(historyEventTypes(jdbc, taskId)).hasSize(threads)
                .allSatisfy(type -> assertThat(type).isEqualTo("RESULT_RECEIVED"));
        assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
        assertGlobalInvariants(jdbc);
    }

    @Test
    void missedCallbackRecoveredByManualReconciliationWithoutOwnerAction() throws Exception {
        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            UUID initiatorId = insertUser(jdbc, "qa-recon-init-" + UUID.randomUUID(), "INITIATOR");
            UUID operatorId = insertUser(jdbc, "qa-recon-op-" + UUID.randomUUID(), "OPERATOR");
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
            TestClock clock = new TestClock(T0);
            ResultProcessingService results = resultService(dataSource, clock);
            ReconciliationRunner runner = reconciliationRunner(dataSource, server.baseUrl(), clock);
            UUID resultId = UUID.randomUUID();
            String message = successMessage(resultId, taskId, UUID.randomUUID(), 1, OCCURRED);
            server.respondWithJournal(List.of(new FakeReconciliationServer.JournalItem(1, message)));

            // Callback потерян: результат существует только во внешнем журнале.
            ReconciliationRunView recovered = runner.run(ReconciliationRunner.Mode.MANUAL, operatorId);

            assertThat(recovered.status()).isEqualTo("COMPLETED");
            assertThat(recovered.cursor()).isEqualTo("1");
            assertThat(recovered.fetchedResults()).isEqualTo(1);
            assertThat(recovered.discrepancies()).hasSize(1);
            assertThat(recovered.discrepancies().get(0).type()).isEqualTo("MISSING_INBOUND_RESULT");
            assertThat(recovered.discrepancies().get(0).resultId()).isEqualTo(resultId);
            List<ReceiptRow> receipts = receipts(jdbc, taskId);
            assertThat(receipts).hasSize(1);
            assertThat(receipts.get(0).source()).isEqualTo("RECONCILIATION");
            assertThat(receipts.get(0).reconciliationRunId()).isEqualTo(recovered.runId());
            assertThat(latestResultPointer(jdbc, taskId)).isEqualTo(receipts.get(0).id());
            assertThat(historyEventTypes(jdbc, taskId)).containsExactly("RESULT_RECOVERED");
            assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
            assertThat(cursorValue(jdbc)).isEqualTo(1);
            RunRow recoveredRow = runById(jdbc, recovered.runId());
            assertThat(recoveredRow.mode()).isEqualTo("MANUAL");
            assertThat(recoveredRow.insertedCount()).isEqualTo(1);
            assertThat(recoveredRow.findingCount()).isEqualTo(1);

            // Повторная сверка не создаёт неконтролируемых побочных эффектов.
            ReconciliationRunView repeated = runner.run(ReconciliationRunner.Mode.MANUAL, operatorId);
            assertThat(repeated.status()).isEqualTo("COMPLETED");
            assertThat(repeated.fetchedResults()).isZero();
            assertThat(repeated.discrepancies()).isEmpty();
            assertThat(receipts(jdbc, taskId)).hasSize(1);
            assertThat(historyEventTypes(jdbc, taskId)).containsExactly("RESULT_RECOVERED");
            assertThat(cursorValue(jdbc)).isEqualTo(1);

            // Поздний дубль того же результата по callback принимается и не ломает состояние.
            ResultProcessingService.Acceptance lateDuplicate = results.receive(message);
            assertThat(lateDuplicate.accepted()).isTrue();
            assertThat(receipts(jdbc, taskId)).hasSize(2);
            assertThat(latestResultPointer(jdbc, taskId))
                    .isEqualTo(receipts(jdbc, taskId).get(1).id());
            assertThat(historyEventTypes(jdbc, taskId))
                    .containsExactly("RESULT_RECOVERED", "RESULT_RECEIVED");
            assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
            assertGlobalInvariants(jdbc);
        }
    }

    @Test
    void callbackDuringMultiTaskReconciliationRunKeepsConsistentState() throws Exception {
        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            DataSource dataSource = dataSource();
            JdbcTemplate jdbc = jdbc(dataSource);
            UUID initiatorId = insertUser(jdbc, "qa-multi-init-" + UUID.randomUUID(), "INITIATOR");
            UUID taskA = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
            UUID taskB = insertTaskWithQueue(jdbc, initiatorId, "PENDING_RESULT", 0, null);
            TestClock clock = new TestClock(T0);
            ResultProcessingService results = resultService(dataSource, clock);
            ReconciliationRunner runner = reconciliationRunner(dataSource, server.baseUrl(), clock);
            String messageA = successMessage(UUID.randomUUID(), taskA, UUID.randomUUID(), 1, OCCURRED);
            String messageB = successMessage(UUID.randomUUID(), taskB, UUID.randomUUID(), 2, OCCURRED);
            server.respondWithJournal(List.of(
                    new FakeReconciliationServer.JournalItem(1, messageA),
                    new FakeReconciliationServer.JournalItem(2, messageB)));
            // Замедленный ответ расширяет окно гонки callback со сверкой.
            server.delayMs(250);

            ReconciliationRunView[] run = new ReconciliationRunView[1];
            List<Object> outcomes = runConcurrently(
                    () -> run[0] = runner.run(ReconciliationRunner.Mode.SCHEDULED, null),
                    () -> results.receive(messageA));

            assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
            assertThat(run[0].status()).isEqualTo("COMPLETED");
            assertThat(run[0].fetchedResults()).isEqualTo(2);
            assertThat(cursorValue(jdbc)).isEqualTo(2);
            // Задание A получено обоими каналами, задание B — только сверкой.
            assertThat(receipts(jdbc, taskA)).hasSize(2);
            assertThat(receipts(jdbc, taskB)).hasSize(1);
            for (UUID taskId : List.of(taskA, taskB)) {
                List<ReceiptRow> receipts = receipts(jdbc, taskId);
                assertThat(latestResultPointer(jdbc, taskId))
                        .isEqualTo(receipts.get(receipts.size() - 1).id());
                assertThat(queueRow(jdbc, taskId).exchangeState()).isEqualTo("PROCESSING_COMPLETED");
            }
            RunRow runRow = runById(jdbc, run[0].runId());
            assertThat(runRow.insertedCount() + runRow.duplicateCount()).isEqualTo(2);
            assertGlobalInvariants(jdbc);
        }
    }
}
