package com.secreate.backend.integration.reconciliation;

import com.secreate.backend.integration.results.ResultProcessingService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Профильные проверки прогона сверки WP-03-09 на реальной PostgreSQL 16
 * (Testcontainers) и реальном HTTP к подменному эмулятору: восстановление
 * пропущенного callback, расхождения и история, дубли и пересечение каналов,
 * неизвестные и повреждённые сообщения, постраничное чтение по hasMore,
 * безопасный FAILED при временном сбое, курсор через перезапуск, поздние
 * сообщения с более ранним occurred_at, ручное закрытие и сериализация
 * конкурентных запусков курсорной блокировкой (main-db §6.5, П13).
 */
class ReconciliationRunnerPostgresTest extends ReconciliationPostgresTestBase {

    private static final OffsetDateTime T1 = OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime T2 = OffsetDateTime.of(2026, 12, 1, 11, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime T3 = OffsetDateTime.of(2026, 12, 1, 12, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void restoresMissingResultWithFindingHistoryAndCounts() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-restore-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Восстановление сверкой", "PENDING_RESULT");
        UUID operatorId = insertOperator(jdbc, "recon-op-" + UUID.randomUUID());
        UUID resultId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(resultId, taskId, operationId, 1, T1))));

            ReconciliationRunView view = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.MANUAL, operatorId);

            assertThat(view.status()).isEqualTo("COMPLETED");
            assertThat(view.cursor()).isEqualTo("1");
            assertThat(view.fetchedResults()).isEqualTo(1);
            assertThat(view.finishedAt()).isNotNull();
            assertThat(view.discrepancies()).hasSize(1);
            ReconciliationRunView.Discrepancy discrepancy = view.discrepancies().get(0);
            assertThat(discrepancy.type()).isEqualTo("MISSING_INBOUND_RESULT");
            assertThat(discrepancy.businessTaskId()).isEqualTo(taskId);
            assertThat(discrepancy.resultId()).isEqualTo(resultId);
            assertThat(discrepancy.detail()).contains("восстановлен");

            // Запрос шёл с курсором 0, лимитом страницы и сервисным токеном.
            FakeReconciliationServer.CapturedRequest request = server.lastRequest();
            assertThat(request.after()).isZero();
            assertThat(request.limit()).isEqualTo(100);
            assertThat(request.serviceToken()).isEqualTo(SERVICE_TOKEN);

            List<RunRow> allRuns = runs(jdbc);
            RunRow run = runById(jdbc, view.runId());
            assertThat(allRuns.stream().filter(row -> row.runId().equals(view.runId()))).hasSize(1);
            assertThat(run.mode()).isEqualTo("MANUAL");
            assertThat(run.operatorId()).isEqualTo(operatorId);
            assertThat(run.status()).isEqualTo("COMPLETED");
            assertThat(run.cursorBefore()).isZero();
            assertThat(run.cursorAfter()).isEqualTo(1);
            assertThat(run.newCursor()).isEqualTo(1);
            assertThat(run.fetchedCount()).isEqualTo(1);
            assertThat(run.insertedCount()).isEqualTo(1);
            assertThat(run.duplicateCount()).isZero();
            assertThat(run.findingCount()).isEqualTo(1);
            assertThat(run.finishedAt()).isNotNull();

            List<ReceiptRow> receipts = receipts(jdbc, taskId);
            assertThat(receipts).hasSize(1);
            assertThat(receipts.get(0).source()).isEqualTo("RECONCILIATION");
            assertThat(receipts.get(0).reconciliationRunId()).isEqualTo(view.runId());
            assertThat(latestResultId(jdbc, taskId)).isEqualTo(receipts.get(0).id());
            assertThat(queueState(jdbc, taskId)).isEqualTo("PROCESSING_COMPLETED");
            assertThat(cursorValue(jdbc)).isEqualTo(1);

            List<FindingRow> findings = findings(jdbc, view.runId());
            assertThat(findings).hasSize(1);
            assertThat(findings.get(0).type()).isEqualTo("MISSING_INBOUND_RESULT");
            assertThat(findings.get(0).status()).isEqualTo("OPEN");
            assertThat(findings.get(0).externalSeq()).isEqualTo(1);

            List<HistoryRow> history = history(jdbc, taskId);
            assertThat(history).hasSize(1);
            assertThat(history.get(0).eventType()).isEqualTo("RESULT_RECOVERED");
            assertThat(history.get(0).runId()).isEqualTo(view.runId());
            assertThat(history.get(0).detail()).contains("\"source\": \"RECONCILIATION\"");
        }
    }

    @Test
    void callbackOverlapIsCountedAsDuplicateAndStoredAgain() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-dup-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Пересечение каналов", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        String message = successMessage(resultId, taskId, UUID.randomUUID(), 7, T1);

        // Callback уже доставил результат до сверки.
        ResultProcessingService.Acceptance callback = processingService(dataSource).receive(message);
        assertThat(callback.accepted()).isTrue();

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(7, message)));

            ReconciliationRunView view = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(view.status()).isEqualTo("COMPLETED");
            assertThat(view.fetchedResults()).isEqualTo(1);
            assertThat(view.discrepancies()).isEmpty();

            RunRow run = runById(jdbc, view.runId());
            assertThat(run.mode()).isEqualTo("SCHEDULED");
            assertThat(run.operatorId()).isNull();
            assertThat(run.duplicateCount()).isEqualTo(1);
            assertThat(run.insertedCount()).isZero();
            assertThat(run.findingCount()).isZero();

            // Каждое фактическое сообщение сохранено: callback и сверка — отдельные записи.
            List<ReceiptRow> receipts = receipts(jdbc, taskId);
            assertThat(receipts).hasSize(2);
            assertThat(receipts.get(0).source()).isEqualTo("CALLBACK");
            assertThat(receipts.get(0).reconciliationRunId()).isNull();
            assertThat(receipts.get(1).source()).isEqualTo("RECONCILIATION");
            assertThat(receipts.get(1).reconciliationRunId()).isEqualTo(view.runId());
            assertThat(latestResultId(jdbc, taskId)).isEqualTo(receipts.get(1).id());

            // Дубль не является восстановлением: обе записи истории — RESULT_RECEIVED.
            assertThat(history(jdbc, taskId))
                    .extracting(HistoryRow::eventType)
                    .containsExactly("RESULT_RECEIVED", "RESULT_RECEIVED");
        }
    }

    @Test
    void unknownTaskIsRecordedAsInboundErrorAndFindingWhileRunContinues() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-unknown-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Известное задание", "PENDING_RESULT");
        UUID unknownTaskId = UUID.randomUUID();
        UUID unknownResultId = UUID.randomUUID();
        UUID knownResultId = UUID.randomUUID();

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(unknownResultId, unknownTaskId, UUID.randomUUID(), 1, T1)),
                    new FakeReconciliationServer.JournalItem(2,
                            successMessage(knownResultId, taskId, UUID.randomUUID(), 2, T2))));

            ReconciliationRunView view = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(view.status()).isEqualTo("COMPLETED");
            assertThat(view.fetchedResults()).isEqualTo(2);
            assertThat(view.discrepancies()).hasSize(2);

            RunRow run = runById(jdbc, view.runId());
            assertThat(run.fetchedCount()).isEqualTo(2);
            assertThat(run.insertedCount()).isEqualTo(1);
            assertThat(run.findingCount()).isEqualTo(2);

            // Неизвестное задание — во входящих ошибках и в расхождениях, без записи получения.
            List<InboundErrorRow> errors = inboundErrors(jdbc).stream()
                    .filter(error -> unknownResultId.equals(error.resultId()))
                    .toList();
            assertThat(errors).hasSize(1);
            assertThat(errors.get(0).errorClass()).isEqualTo("UNKNOWN_BUSINESS_TASK");
            assertThat(errors.get(0).businessTaskId()).isEqualTo(unknownTaskId);
            assertThat(errors.get(0).resultId()).isEqualTo(unknownResultId);

            List<FindingRow> findings = findings(jdbc, view.runId());
            assertThat(findings).hasSize(2);
            assertThat(findings.get(0).businessTaskId()).isEqualTo(unknownTaskId);
            assertThat(findings.get(0).detail()).contains("неизвестное задание");
            assertThat(findings.get(1).businessTaskId()).isEqualTo(taskId);
            assertThat(findings.get(1).detail()).contains("восстановлен");

            assertThat(receipts(jdbc, taskId)).hasSize(1);
            assertThat(cursorValue(jdbc)).isEqualTo(2);
        }
    }

    @Test
    void malformedItemGoesToInboundErrorsAndCursorAdvancesPastIt() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID malformedResultId = UUID.randomUUID();
        String malformed = "{\"resultId\":\"" + malformedResultId + "\",\"note\":\"нет обязательных полей\"}";

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(9, malformed)));

            ReconciliationRunner runner = runner(dataSource, server.baseUrl());
            ReconciliationRunView first = runner.run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(first.status()).isEqualTo("COMPLETED");
            assertThat(first.fetchedResults()).isEqualTo(1);
            assertThat(first.discrepancies()).isEmpty();
            assertThat(runById(jdbc, first.runId()).insertedCount()).isZero();
            assertThat(cursorValue(jdbc)).isEqualTo(9);

            List<InboundErrorRow> errors = inboundErrors(jdbc).stream()
                    .filter(error -> malformedResultId.equals(error.resultId()))
                    .toList();
            assertThat(errors).hasSize(1);
            assertThat(errors.get(0).errorClass()).isEqualTo("MALFORMED_PAYLOAD");

            // Курсор прошёл повреждённое сообщение: повторный запуск не дублирует ошибку.
            ReconciliationRunView second = runner.run(ReconciliationRunner.Mode.SCHEDULED, null);
            assertThat(second.status()).isEqualTo("COMPLETED");
            assertThat(second.fetchedResults()).isZero();
            assertThat(inboundErrors(jdbc).stream()
                    .filter(error -> malformedResultId.equals(error.resultId())))
                    .hasSize(1);
        }
    }

    @Test
    void readsAllPagesByHasMore() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-pages-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Постраничная сверка", "PENDING_RESULT");

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1)),
                    new FakeReconciliationServer.JournalItem(2,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 2, T1)),
                    new FakeReconciliationServer.JournalItem(3,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 3, T2)),
                    new FakeReconciliationServer.JournalItem(4,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 4, T2)),
                    new FakeReconciliationServer.JournalItem(5,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 5, T3))));

            ReconciliationProperties properties = new ReconciliationProperties(
                    server.baseUrl(), SERVICE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5),
                    2, 100, Duration.ofSeconds(10));
            ReconciliationRunView view = runner(dataSource, properties)
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(view.status()).isEqualTo("COMPLETED");
            assertThat(view.fetchedResults()).isEqualTo(5);
            assertThat(view.cursor()).isEqualTo("5");
            assertThat(server.captured()).extracting(FakeReconciliationServer.CapturedRequest::after)
                    .containsExactly(0L, 2L, 4L);
            assertThat(server.captured()).extracting(FakeReconciliationServer.CapturedRequest::limit)
                    .containsExactly(2, 2, 2);
            assertThat(receipts(jdbc, taskId)).hasSize(5);
            assertThat(cursorValue(jdbc)).isEqualTo(5);

            // Дубли первой страницы не воспринимаются как восстановление.
            RunRow run = runById(jdbc, view.runId());
            assertThat(run.insertedCount()).isEqualTo(5);
            assertThat(run.duplicateCount()).isZero();
        }
    }

    @Test
    void fetchFailureRecordsFailedRunAndNextRunRecoversWithoutOwnerAction() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-fail-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Временный сбой эмулятора", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.failWith(503, "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\"}");

            ReconciliationRunView failed = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(failed.status()).isEqualTo("FAILED");
            assertThat(failed.fetchedResults()).isZero();
            assertThat(failed.discrepancies()).isEmpty();

            RunRow failedRun = runById(jdbc, failed.runId());
            assertThat(failedRun.status()).isEqualTo("FAILED");
            assertThat(failedRun.errorMessage()).contains("503");
            assertThat(failedRun.errorMessage()).doesNotContain(SERVICE_TOKEN);
            assertThat(failedRun.newCursor()).isNull();
            assertThat(failedRun.insertedCount()).isZero();
            assertThat(failedRun.finishedAt()).isNotNull();
            // Ничего не применено: ни курсора, ни получений, ни смены состояния.
            assertThat(cursorValue(jdbc)).isNull();
            assertThat(receipts(jdbc, taskId)).isEmpty();
            assertThat(queueState(jdbc, taskId)).isEqualTo("PENDING_RESULT");

            // Эмулятор восстановился: следующий запуск (после «перезапуска» — новый
            // экземпляр прогона) восстанавливает результат без действий владельца.
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(resultId, taskId, UUID.randomUUID(), 1, T1))));

            ReconciliationRunView recovered = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(recovered.status()).isEqualTo("COMPLETED");
            assertThat(recovered.fetchedResults()).isEqualTo(1);
            assertThat(receipts(jdbc, taskId)).hasSize(1);
            assertThat(cursorValue(jdbc)).isEqualTo(1);
            assertThat(runById(jdbc, recovered.runId()).status()).isEqualTo("COMPLETED");
            assertThat(runById(jdbc, recovered.runId()).cursorBefore()).isZero();
        }
    }

    @Test
    void cursorSurvivesRestartAndLateMessageWithOldOccurredAtBecomesActual() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-restart-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Курсор и поздние сообщения", "PENDING_RESULT");
        UUID lateResultId = UUID.randomUUID();

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T2)),
                    new FakeReconciliationServer.JournalItem(2,
                            failureMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 2, T3,
                                    "Сбой исполнения"))));

            ReconciliationRunner beforeRestart = runner(dataSource, server.baseUrl());
            ReconciliationRunView first = beforeRestart.run(ReconciliationRunner.Mode.SCHEDULED, null);
            assertThat(first.cursor()).isEqualTo("2");
            List<ReceiptRow> afterFirst = receipts(jdbc, taskId);
            assertThat(afterFirst).hasSize(2);
            assertThat(latestResultId(jdbc, taskId)).isEqualTo(afterFirst.get(1).id());

            // «Перезапуск»: новый экземпляр прогона читает курсор из БД.
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T2)),
                    new FakeReconciliationServer.JournalItem(2,
                            failureMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 2, T3,
                                    "Сбой исполнения")),
                    // Позднее сообщение с occurred_at раньше уже полученных.
                    new FakeReconciliationServer.JournalItem(3,
                            successMessage(lateResultId, taskId, UUID.randomUUID(), 3, T1))));

            ReconciliationRunner afterRestart = runner(dataSource, server.baseUrl());
            ReconciliationRunView second = afterRestart.run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(second.status()).isEqualTo("COMPLETED");
            assertThat(second.fetchedResults()).isEqualTo(1);
            assertThat(server.lastRequest().after()).isEqualTo(2);
            assertThat(cursorValue(jdbc)).isEqualTo(3);

            List<ReceiptRow> receipts = receipts(jdbc, taskId);
            assertThat(receipts).hasSize(3);
            // Актуально последнее полученное сообщение независимо от occurred_at.
            assertThat(latestResultId(jdbc, taskId)).isEqualTo(receipts.get(2).id());
            assertThat(receipts.get(2).resultId()).isEqualTo(lateResultId);
            assertThat(receipts.get(2).occurredAt().toInstant()).isEqualTo(T1.toInstant());
        }
    }

    @Test
    void restoredSuccessAfterLostAcceptanceCompletesExchangeWithoutFakeAcceptance() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-lost-" + UUID.randomUUID());
        // Ответ о приёме потерян: обмен всё ещё ждёт повторной отправки.
        UUID taskId = insertTask(jdbc, initiatorId, "Потерянный ответ приёма", "PENDING_RETRY");

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1))));

            ReconciliationRunView view = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.SCHEDULED, null);

            assertThat(view.status()).isEqualTo("COMPLETED");
            // Фактический успех восстановлен сверкой: зелёное «Выполнено» по факту,
            // без подделки подтверждения приёма.
            assertThat(queueState(jdbc, taskId)).isEqualTo("PROCESSING_COMPLETED");
            assertThat(latestResultId(jdbc, taskId)).isNotNull();
            Long accepted = jdbc.queryForObject(
                    "SELECT count(*) FROM tasks WHERE business_task_id = ? AND accepted_at IS NOT NULL",
                    Long.class, taskId);
            assertThat(accepted).isZero();
        }
    }

    @Test
    void lateResultAfterManualClosureKeepsClosureAndUpdatesFacts() {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-closed-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Поздний результат после закрытия", "PENDING_RESULT");
        UUID operatorId = insertOperator(jdbc, "recon-closer-" + UUID.randomUUID());
        insertManualClosure(jdbc, taskId, operatorId);

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1))));

            ReconciliationRunView view = runner(dataSource, server.baseUrl())
                    .run(ReconciliationRunner.Mode.MANUAL, operatorId);

            assertThat(view.status()).isEqualTo("COMPLETED");
            // Результат принят и учтён, но ручное закрытие не отменено.
            assertThat(receipts(jdbc, taskId)).hasSize(1);
            assertThat(latestResultId(jdbc, taskId)).isNotNull();
            assertThat(queueState(jdbc, taskId)).isEqualTo("MANUALLY_CLOSED");
            Long closures = jdbc.queryForObject(
                    "SELECT count(*) FROM manual_closures WHERE business_task_id = ?", Long.class, taskId);
            assertThat(closures).isEqualTo(1);
        }
    }

    @Test
    void concurrentRunsAreSerializedByCursorLock() throws Exception {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-race-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Конкурентные запуски", "PENDING_RESULT");

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.delayMs(250);
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1)),
                    new FakeReconciliationServer.JournalItem(2,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 2, T2)),
                    new FakeReconciliationServer.JournalItem(3,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 3, T3))));

            ReconciliationRunner runner = runner(dataSource, server.baseUrl());
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ReconciliationRunView> first =
                        pool.submit(() -> runner.run(ReconciliationRunner.Mode.SCHEDULED, null));
                Future<ReconciliationRunView> second =
                        pool.submit(() -> runner.run(ReconciliationRunner.Mode.SCHEDULED, null));
                ReconciliationRunView firstView = first.get(30, java.util.concurrent.TimeUnit.SECONDS);
                ReconciliationRunView secondView = second.get(30, java.util.concurrent.TimeUnit.SECONDS);

                assertThat(firstView.status()).isEqualTo("COMPLETED");
                assertThat(secondView.status()).isEqualTo("COMPLETED");
                // Чтение журнала не пересекалось: курсорная блокировка сериализует запуски.
                assertThat(server.maxObservedConcurrency()).isEqualTo(1);
                // Диапазон прочитан один раз: второй запуск увидел продвинутый курсор.
                assertThat(firstView.fetchedResults() + secondView.fetchedResults()).isEqualTo(3);
                assertThat(receipts(jdbc, taskId)).hasSize(3);
                assertThat(cursorValue(jdbc)).isEqualTo(3);
                List<RunRow> runs = runs(jdbc).stream()
                        .filter(run -> run.runId().equals(firstView.runId())
                                || run.runId().equals(secondView.runId()))
                        .toList();
                assertThat(runs).hasSize(2);
                RunRow empty = runs.stream()
                        .filter(run -> run.fetchedCount() == 0).findFirst().orElseThrow();
                assertThat(empty.cursorBefore()).isEqualTo(3);
                assertThat(empty.cursorAfter()).isEqualTo(3);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void manualRunFailsFastWhenCursorLockIsBusyAndLeavesNoRunRecord() throws Exception {
        DataSource dataSource = dataSource();
        var jdbc = jdbcTemplate(dataSource);
        UUID initiatorId = insertUser(jdbc, "recon-lock-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Занятый курсор", "PENDING_RESULT");
        UUID operatorId = insertOperator(jdbc, "recon-lock-op-" + UUID.randomUUID());

        try (FakeReconciliationServer server = FakeReconciliationServer.start()) {
            server.delayMs(1500);
            server.respondWithJournal(FakeReconciliationServer.journal(
                    new FakeReconciliationServer.JournalItem(1,
                            successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, T1))));

            ReconciliationProperties shortLock = new ReconciliationProperties(
                    server.baseUrl(), SERVICE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(10),
                    100, 100, Duration.ofMillis(200));
            ReconciliationRunner scheduledRunner = runner(dataSource, server.baseUrl());
            ReconciliationRunner manualRunner = runner(dataSource, shortLock);

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<ReconciliationRunView> scheduled =
                        pool.submit(() -> scheduledRunner.run(ReconciliationRunner.Mode.SCHEDULED, null));
                awaitUntil(() -> server.requestCount() >= 1, Duration.ofSeconds(10));

                assertThatThrownBy(() -> manualRunner.run(ReconciliationRunner.Mode.MANUAL, operatorId))
                        .isInstanceOf(CursorLockTimeoutException.class);

                ReconciliationRunView scheduledView = scheduled.get(30, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(scheduledView.status()).isEqualTo("COMPLETED");
                // Неудачная попытка ручного запуска не оставила записи в журнале.
                assertThat(runById(jdbc, scheduledView.runId()).mode()).isEqualTo("SCHEDULED");
                assertThat(runs(jdbc).stream().filter(run -> operatorId.equals(run.operatorId())))
                        .isEmpty();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void awaitUntil(BooleanSupplier condition, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("Условие не выполнено за " + timeout);
    }
}
