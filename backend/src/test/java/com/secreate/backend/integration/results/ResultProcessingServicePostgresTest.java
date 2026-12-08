package com.secreate.backend.integration.results;

import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные PostgreSQL-проверки общего обработчика результатов WP-03-07:
 * сохранение каждого получения, монотонный порядок, актуальность по факту
 * получения, поздний результат после закрытия, безопасные входящие ошибки
 * и отсутствие незаметного изменения состояния (main-db §3.9–§3.10, §6.4, §7).
 */
class ResultProcessingServicePostgresTest extends ResultsPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final ResultProcessingService service = service(dataSource);
    private final TaskDetailsAssembler assembler = new TaskDetailsAssembler(jdbc);

    @Test
    void successResultIsStoredCompletesExchangeAndGivesDoneWithoutAcceptedAt() {
        UUID initiatorId = insertUser(jdbc, "res-success-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Успешный результат", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC)
                .minusMinutes(2)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

        ResultProcessingService.Acceptance outcome = service.receive(
                successMessage(resultId, taskId, UUID.randomUUID(), 101, occurredAt));

        assertThat(outcome.accepted()).isTrue();
        assertThat(outcome.receivedAt()).isNotNull();

        List<ResultRow> rows = receivedResults(jdbc, taskId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).resultId()).isEqualTo(resultId);
        assertThat(rows.get(0).outcome()).isEqualTo("SUCCESS");
        assertThat(rows.get(0).occurredAt().toInstant())
                .isEqualTo(occurredAt.toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));

        Long pointer = latestPointer(jdbc, taskId);
        assertThat(pointer).isEqualTo(rows.get(0).id());

        assertThat(queueState(jdbc, taskId)).isEqualTo("PROCESSING_COMPLETED");
        assertThat(acceptedAt(jdbc, taskId)).isNull();

        List<String> history = historyEventTypes(jdbc, taskId);
        assertThat(history).containsExactly("RESULT_RECEIVED");

        TaskDetails details = assembler.assemble(taskId);
        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.SUCCESS);
        assertThat(details.actualResult().payload().get("sum").asInt()).isEqualTo(42);
    }

    @Test
    void duplicateDeliveryWithSameResultIdIsStoredAsSeparateRecord() {
        UUID initiatorId = insertUser(jdbc, "res-duplicate-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Повторная доставка", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        String message = successMessage(resultId, taskId, UUID.randomUUID(), 7,
                OffsetDateTime.now(ZoneOffset.UTC));

        assertThat(service.receive(message).accepted()).isTrue();
        assertThat(service.receive(message).accepted()).isTrue();

        List<ResultRow> rows = receivedResults(jdbc, taskId);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).resultId()).isEqualTo(resultId);
        assertThat(rows.get(1).resultId()).isEqualTo(resultId);
        assertThat(rows.get(1).receiveSequence()).isGreaterThan(rows.get(0).receiveSequence());
        assertThat(latestPointer(jdbc, taskId)).isEqualTo(rows.get(1).id());
        assertThat(historyEventTypes(jdbc, taskId))
                .containsExactly("RESULT_RECEIVED", "RESULT_RECEIVED");
        assertThat(inboundErrorsForResult(jdbc, resultId)).isEmpty();
    }

    @Test
    void laterReceivedMessageWithEarlierOccurredAtBecomesActual() {
        UUID initiatorId = insertUser(jdbc, "res-order-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Порядок получения", "PENDING_RESULT");
        // Подтверждённый приём не откатывается последующими техническими событиями:
        // зелёное «Выполнено» остаётся и после актуальной ошибки исполнения.
        jdbc.update("UPDATE tasks SET created_at = ?, accepted_at = ? WHERE business_task_id = ?",
                toTimestamp(OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(10)),
                toTimestamp(OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5)), taskId);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID successResultId = UUID.randomUUID();
        UUID failureResultId = UUID.randomUUID();

        // Сначала успех с поздним occurred_at...
        assertThat(service.receive(successMessage(successResultId, taskId, UUID.randomUUID(), 5,
                now.plusMinutes(10))).accepted()).isTrue();
        // ...затем задержанная ошибка с более ранним occurred_at: актуальна она.
        assertThat(service.receive(failureMessage(failureResultId, taskId, UUID.randomUUID(), 6,
                now.minusMinutes(30), "Исполнение завершилось ошибкой")).accepted()).isTrue();

        List<ResultRow> rows = receivedResults(jdbc, taskId);
        assertThat(rows).hasSize(2);
        ResultRow actual = rows.stream()
                .filter(row -> row.id() == latestPointer(jdbc, taskId))
                .findFirst().orElseThrow();
        assertThat(actual.resultId()).isEqualTo(failureResultId);
        assertThat(actual.outcome()).isEqualTo("FAILURE");
        // Более раннее по occurred_at сообщение не отменяет более позднее получение:
        // первый успех остаётся в журнале, но не актуален.
        assertThat(rows.get(0).resultId()).isEqualTo(successResultId);

        TaskDetails details = assembler.assemble(taskId);
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.FAILURE);
        assertThat(details.actualResult().userMessage()).isEqualTo("Исполнение завершилось ошибкой");
        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);

        List<com.fasterxml.jackson.databind.JsonNode> detailsJson = historyDetails(jdbc, taskId);
        assertThat(detailsJson).hasSize(2);
        assertThat(detailsJson.get(0).get("actual").asBoolean()).isTrue();
        assertThat(detailsJson.get(1).get("actual").asBoolean()).isTrue();
        assertThat(detailsJson.get(0).get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(detailsJson.get(1).get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(detailsJson.get(1).get("receiveSequence").asLong())
                .isGreaterThan(detailsJson.get(0).get("receiveSequence").asLong());
    }

    @Test
    void pointerNeverMovesBackwardsToEarlierReceiveSequence() {
        UUID initiatorId = insertUser(jdbc, "res-stale-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Защита указателя", "PENDING_RESULT");
        ReceivedResultRepository repository = new ReceivedResultRepository(jdbc);

        ResultMessage first = new ResultMessage(UUID.randomUUID(), taskId, "EXECUTION", UUID.randomUUID(),
                "SUCCESS", "{\"n\":1}", null, OffsetDateTime.now(ZoneOffset.UTC), 70, null);
        ResultMessage second = new ResultMessage(UUID.randomUUID(), taskId, "EXECUTION", UUID.randomUUID(),
                "FAILURE", null, "Ошибка после успеха", OffsetDateTime.now(ZoneOffset.UTC), 71, null);
        OffsetDateTime receivedAt = OffsetDateTime.now(ZoneOffset.UTC);
        var firstRow = repository.insertReceivedResult(first, receivedAt);
        var secondRow = repository.insertReceivedResult(second, receivedAt);
        jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?",
                secondRow.id(), taskId);

        // Запись с меньшим receive_sequence не перезаписывает более позднюю (§7).
        assertThat(repository.makeActualIfNewer(taskId, firstRow.id(), firstRow.receiveSequence()))
                .isFalse();
        assertThat(latestPointer(jdbc, taskId)).isEqualTo(secondRow.id());

        // Новая запись с большим receive_sequence снова становится актуальной.
        assertThat(repository.makeActualIfNewer(taskId, firstRow.id(), Long.MAX_VALUE)).isTrue();
        assertThat(latestPointer(jdbc, taskId)).isEqualTo(firstRow.id());
    }

    @Test
    void lateSuccessAfterManualCloseChangesActualResultButKeepsClosure() {
        UUID initiatorId = insertUser(jdbc, "res-late-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Поздний результат после закрытия", "MANUALLY_CLOSED");
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, 'Не требуется', 'не требуется', ?, ?)",
                taskId, initiatorId, toTimestamp(nowMinusMinutes(5)));

        ResultProcessingService.Acceptance outcome = service.receive(
                successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 30,
                        OffsetDateTime.now(ZoneOffset.UTC)));

        assertThat(outcome.accepted()).isTrue();
        assertThat(receivedResults(jdbc, taskId)).hasSize(1);
        assertThat(queueState(jdbc, taskId)).isEqualTo("MANUALLY_CLOSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM manual_closures WHERE business_task_id = ?",
                Long.class, taskId)).isEqualTo(1);

        TaskDetails details = assembler.assemble(taskId);
        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.SUCCESS);
        assertThat(details.manualClose()).isNotNull();
        assertThat(details.manualClose().reason()).isEqualTo("Не требуется");
    }

    @Test
    void unknownBusinessTaskIsRejectedSafelyWithInboundError() {
        UUID taskId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        long tasksBefore = countAll(jdbc, "tasks");
        long resultsBefore = countAll(jdbc, "received_results");
        long historyBefore = countAll(jdbc, "task_history");

        ResultProcessingService.Acceptance outcome = service.receive(
                successMessage(resultId, taskId, UUID.randomUUID(), 40,
                        OffsetDateTime.now(ZoneOffset.UTC)));

        assertThat(outcome.accepted()).isFalse();
        assertThat(outcome.errorStatus()).isEqualTo(409);
        assertThat(outcome.errorCode()).isEqualTo("CONFLICT");

        List<InboundErrorRow> errors = inboundErrorsForResult(jdbc, resultId);
        assertThat(errors).hasSize(1);
        InboundErrorRow error = errors.get(0);
        assertThat(error.errorClass()).isEqualTo("UNKNOWN_BUSINESS_TASK");
        assertThat(error.businessTaskId()).isEqualTo(taskId);
        assertThat(error.resultId()).isEqualTo(resultId);
        assertThat(error.authPassed()).isTrue();
        assertThat(error.status()).isEqualTo("OPEN");
        assertThat(error.diagnostic()).contains(taskId.toString());

        assertThat(countAll(jdbc, "tasks")).isEqualTo(tasksBefore);
        assertThat(countAll(jdbc, "received_results")).isEqualTo(resultsBefore);
        assertThat(countAll(jdbc, "task_history")).isEqualTo(historyBefore);
    }

    @Test
    void malformedJsonIsRecordedWithNullIdentifiersAndWithoutStateChange() {
        UUID initiatorId = insertUser(jdbc, "res-malformed-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Повреждённое сообщение", "PENDING_RESULT");
        String queueBefore = queueState(jdbc, taskId);
        OffsetDateTime pointerBefore = acceptedAt(jdbc, taskId);

        ResultProcessingService.Acceptance outcome = service.receive("{not-json");

        assertThat(outcome.accepted()).isFalse();
        assertThat(outcome.errorStatus()).isEqualTo(400);
        assertThat(outcome.errorCode()).isEqualTo("VALIDATION_ERROR");

        InboundErrorRow error = lastInboundError(jdbc);
        assertThat(error.errorClass()).isEqualTo("MALFORMED_PAYLOAD");
        assertThat(error.businessTaskId()).isNull();
        assertThat(error.resultId()).isNull();
        assertThat(error.operationId()).isNull();
        assertThat(error.authPassed()).isTrue();
        assertThat(error.sanitizedPayload()).contains("unparseable");
        assertThat(error.sanitizedPayload()).doesNotContain("at com.", "stackTrace");

        assertThat(receivedResults(jdbc, taskId)).isEmpty();
        assertThat(queueState(jdbc, taskId)).isEqualTo(queueBefore);
        assertThat(acceptedAt(jdbc, taskId)).isEqualTo(pointerBefore);
    }

    @Test
    void schemaViolationsAreMalformedIncludingMissingBusinessTaskIdAndOverlongError() {
        long resultsBefore = countAll(jdbc, "received_results");

        ResultProcessingService.Acceptance missingTask = service.receive(
                "{\"resultId\":\"" + UUID.randomUUID() + "\",\"source\":\"EXECUTION\","
                        + "\"operationId\":null,\"outcome\":\"SUCCESS\",\"payload\":{},"
                        + "\"occurredAt\":\"2026-12-08T10:00:00Z\",\"sequence\":1}");
        assertThat(missingTask.accepted()).isFalse();
        assertThat(missingTask.errorStatus()).isEqualTo(400);
        InboundErrorRow missingTaskError = lastInboundError(jdbc);
        assertThat(missingTaskError.errorClass()).isEqualTo("MALFORMED_PAYLOAD");
        assertThat(missingTaskError.businessTaskId()).isNull();
        assertThat(missingTaskError.diagnostic()).contains("businessTaskId");

        ResultProcessingService.Acceptance successWithoutPayload = service.receive(
                "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                        + "\"source\":\"EXECUTION\",\"operationId\":null,\"outcome\":\"SUCCESS\","
                        + "\"occurredAt\":\"2026-12-08T10:00:00Z\",\"sequence\":2}");
        assertThat(successWithoutPayload.accepted()).isFalse();
        assertThat(lastInboundError(jdbc).diagnostic()).contains("payload");

        ResultProcessingService.Acceptance extraField = service.receive(
                "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                        + "\"source\":\"EXECUTION\",\"operationId\":null,\"outcome\":\"FAILURE\","
                        + "\"errorMessage\":\"Ошибка\",\"occurredAt\":\"2026-12-08T10:00:00Z\","
                        + "\"sequence\":3,\"extra\":true}");
        assertThat(extraField.accepted()).isFalse();
        assertThat(lastInboundError(jdbc).diagnostic()).contains("extra");

        ResultProcessingService.Acceptance correctedWithOperation = service.receive(
                "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                        + "\"source\":\"CORRECTED\",\"operationId\":\"" + UUID.randomUUID() + "\","
                        + "\"outcome\":\"SUCCESS\",\"payload\":{},"
                        + "\"occurredAt\":\"2026-12-08T10:00:00Z\",\"sequence\":4}");
        assertThat(correctedWithOperation.accepted()).isFalse();
        assertThat(lastInboundError(jdbc).diagnostic()).contains("CORRECTED");

        String overlong = "x".repeat(4001);
        ResultProcessingService.Acceptance overlongError = service.receive(
                "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                        + "\"source\":\"EXECUTION\",\"operationId\":null,\"outcome\":\"FAILURE\","
                        + "\"errorMessage\":\"" + overlong + "\",\"occurredAt\":\"2026-12-08T10:00:00Z\","
                        + "\"sequence\":5}");
        assertThat(overlongError.accepted()).isFalse();
        assertThat(lastInboundError(jdbc).diagnostic()).contains("errorMessage");

        assertThat(countAll(jdbc, "received_results")).isEqualTo(resultsBefore);
    }

    @Test
    void correctedResultWithNullOperationIsAccepted() {
        UUID initiatorId = insertUser(jdbc, "res-corrected-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Исправленный результат", "PROCESSING_COMPLETED");
        String message = "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + taskId + "\","
                + "\"source\":\"CORRECTED\",\"operationId\":null,\"outcome\":\"FAILURE\","
                + "\"errorMessage\":\"Исправленная запись об ошибке\","
                + "\"occurredAt\":\"2026-12-08T09:00:00Z\",\"sequence\":50}";

        ResultProcessingService.Acceptance outcome = service.receive(message);

        assertThat(outcome.accepted()).isTrue();
        List<ResultRow> rows = receivedResults(jdbc, taskId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).outcome()).isEqualTo("FAILURE");
    }

    @Test
    void unexpectedProcessingFailureRollsBackAndRecordsTemporarilyUnprocessable() {
        DataSource failingSource = dataSource();
        JdbcTemplate failingJdbc = jdbcTemplate(failingSource);
        ReceivedResultRepository insertThenFail = new InsertThenFailRepository(failingJdbc);
        ResultProcessingService failingService = new ResultProcessingService(
                new DataSourceTransactionManager(failingSource),
                insertThenFail,
                new InboundErrorRecorder(failingJdbc),
                java.time.Clock.systemUTC());

        UUID initiatorId = insertUser(failingJdbc, "res-temporary-" + UUID.randomUUID());
        UUID taskId = insertTask(failingJdbc, initiatorId, "Временный сбой", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        long resultsBefore = countAll(failingJdbc, "received_results");
        long historyBefore = countAll(failingJdbc, "task_history");

        ResultProcessingService.Acceptance outcome = failingService.receive(
                successMessage(resultId, taskId, UUID.randomUUID(), 60,
                        OffsetDateTime.now(ZoneOffset.UTC)));

        assertThat(outcome.accepted()).isFalse();
        assertThat(outcome.errorStatus()).isEqualTo(500);
        assertThat(outcome.errorCode()).isEqualTo("INTERNAL_ERROR");

        // Транзакция обработки откатилась целиком: записи результата и истории нет.
        assertThat(countAll(failingJdbc, "received_results")).isEqualTo(resultsBefore);
        assertThat(countAll(failingJdbc, "task_history")).isEqualTo(historyBefore);
        assertThat(receivedResults(failingJdbc, taskId)).isEmpty();
        assertThat(queueState(failingJdbc, taskId)).isEqualTo("PENDING_RESULT");

        List<InboundErrorRow> errors = inboundErrorsForResult(failingJdbc, resultId);
        assertThat(errors).hasSize(1);
        InboundErrorRow error = errors.get(0);
        assertThat(error.errorClass()).isEqualTo("TEMPORARILY_UNPROCESSABLE");
        assertThat(error.businessTaskId()).isEqualTo(taskId);
        assertThat(error.resultId()).isEqualTo(resultId);
        assertThat(error.authPassed()).isTrue();
        assertThat(error.status()).isEqualTo("OPEN");
        assertThat(error.diagnostic()).contains("DataIntegrityViolationException");
        assertThat(error.diagnostic()).doesNotContain("at com.", "\tat ");
        assertThat(error.sanitizedPayload()).contains("\"sum\"").contains("42");
    }

    @Test
    void concurrentResultsAreAllStoredAndActualIsMaxReceiveSequence() throws Exception {
        UUID initiatorId = insertUser(jdbc, "res-concurrent-" + UUID.randomUUID());
        UUID taskId = insertTask(jdbc, initiatorId, "Конкурентные результаты", "PENDING_RESULT");
        int threads = 6;
        int perThread = 4;
        List<Thread> workers = java.util.stream.IntStream.range(0, threads)
                .mapToObj(worker -> new Thread(() -> {
                    for (int i = 0; i < perThread; i++) {
                        boolean success = (worker + i) % 2 == 0;
                        String message = success
                                ? successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(),
                                1000 + worker * perThread + i, OffsetDateTime.now(ZoneOffset.UTC))
                                : failureMessage(UUID.randomUUID(), taskId, UUID.randomUUID(),
                                1000 + worker * perThread + i, OffsetDateTime.now(ZoneOffset.UTC),
                                "Ошибка " + worker + "/" + i);
                        assertThat(service.receive(message).accepted()).isTrue();
                    }
                }))
                .toList();
        for (Thread worker : workers) {
            worker.start();
        }
        for (Thread worker : workers) {
            worker.join();
        }

        List<ResultRow> rows = receivedResults(jdbc, taskId);
        assertThat(rows).hasSize(threads * perThread);
        List<Long> sequences = rows.stream().map(ResultRow::receiveSequence).sorted().toList();
        assertThat(sequences).doesNotHaveDuplicates();
        long maxSequence = sequences.get(sequences.size() - 1);
        ResultRow actual = rows.stream()
                .filter(row -> row.id() == latestPointer(jdbc, taskId)).findFirst().orElseThrow();
        assertThat(actual.receiveSequence()).isEqualTo(maxSequence);
        assertThat(queueState(jdbc, taskId)).isEqualTo("PROCESSING_COMPLETED");
    }

    /** Репозиторий, имитирующий сбой после частичной записи в той же транзакции. */
    private static final class InsertThenFailRepository extends ReceivedResultRepository {

        private InsertThenFailRepository(JdbcTemplate jdbc) {
            super(jdbc);
        }

        @Override
        public InsertedResult insertReceivedResult(ResultMessage message, OffsetDateTime receivedAt) {
            super.insertReceivedResult(message, receivedAt);
            throw new DataIntegrityViolationException("имитация сбоя после частичной записи");
        }
    }

    private static java.sql.Timestamp toTimestamp(OffsetDateTime value) {
        return java.sql.Timestamp.from(value.toInstant());
    }

    private static OffsetDateTime nowMinusMinutes(int minutes) {
        return OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(minutes);
    }

    private static Long latestPointer(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? (Long) rs.getObject(1) : null, businessTaskId);
    }

    private static String queueState(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject("SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId);
    }

    private static OffsetDateTime acceptedAt(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT accepted_at FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? rs.getObject(1, OffsetDateTime.class) : null, businessTaskId);
    }

    private static List<String> historyEventTypes(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    private static List<com.fasterxml.jackson.databind.JsonNode> historyDetails(JdbcTemplate jdbc,
                                                                                UUID businessTaskId) {
        List<String> raw = jdbc.queryForList(
                "SELECT detail::text FROM task_history WHERE business_task_id = ? AND event_type = 'RESULT_RECEIVED'"
                        + " ORDER BY id", String.class, businessTaskId);
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            List<com.fasterxml.jackson.databind.JsonNode> nodes = new java.util.ArrayList<>();
            for (String json : raw) {
                nodes.add(mapper.readTree(json));
            }
            return nodes;
        } catch (Exception e) {
            throw new IllegalStateException("Детали истории не являются JSON", e);
        }
    }

    private static long countAll(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static List<InboundErrorRow> inboundErrorsForResult(JdbcTemplate jdbc, UUID resultId) {
        return inboundErrors(jdbc).stream()
                .filter(error -> resultId.equals(error.resultId()))
                .collect(Collectors.toList());
    }

    private static InboundErrorRow lastInboundError(JdbcTemplate jdbc) {
        List<InboundErrorRow> errors = inboundErrors(jdbc);
        assertThat(errors).isNotEmpty();
        return errors.get(errors.size() - 1);
    }
}
