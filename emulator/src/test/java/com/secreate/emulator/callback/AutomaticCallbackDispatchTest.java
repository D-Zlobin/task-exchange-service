package com.secreate.emulator.callback;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-03-03 (автоматический callback-диспетчер) против
 * реальной PostgreSQL и независимого HTTP-получателя: полный ResultMessage,
 * журнал команд/попыток, порядок по seq, задержанные и удержанные результаты,
 * недоступность основного backend и повторные попытки. Условия ожидания
 * опираются на состояние БД, а HTTP-запросы связываются с результатом по
 * содержимому тела — устойчиво к параллельным попыткам планировщика.
 */
class AutomaticCallbackDispatchTest extends CallbackTestBase {

    @Test
    void pendingResultIsDeliveredWithFullContractResultMessage() throws Exception {
        SubmittedTask task = submitTask();
        long seq = resultSeq(task.businessTaskId());

        awaitUntil("результат доставлен", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));

        CallbackReceiverServer.CapturedRequest request = requestForResult(resultResultId(seq));
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/integration/results");
        assertThat(request.serviceToken()).isEqualTo(SERVICE_TOKEN);
        assertThat(request.contentType()).startsWith("application/json");

        JsonNode message = objectMapper.readTree(request.body());
        assertThat(message.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "resultId", "businessTaskId", "source", "operationId", "outcome",
                "payload", "occurredAt", "sequence", "correlationId");
        assertThat(message.get("resultId").asText()).isEqualTo(resultResultId(seq));
        assertThat(message.get("businessTaskId").asText()).isEqualTo(task.businessTaskId().toString());
        assertThat(message.get("operationId").asText()).isEqualTo(task.operationId().toString());
        assertThat(message.get("source").asText()).isEqualTo("EXECUTION");
        assertThat(message.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(message.get("payload").get("processed").asBoolean()).isTrue();
        assertThat(message.get("occurredAt").asText()).isNotBlank();
        assertThat(message.get("sequence").asLong()).isEqualTo(seq);
        assertThat(message.get("correlationId").asText()).isEqualTo(task.correlationId().toString());

        Map<String, Object> command = onlyCommand();
        assertThat(command.get("kind")).isEqualTo("AUTOMATIC");
        assertThat(objectMapper.readTree(command.get("ordered_result_ids").toString()))
                .isEqualTo(objectMapper.readTree("[\"" + resultResultId(seq) + "\"]"));
        assertThat(command.get("created_by_owner_account_id")).isNull();
        assertThat(command.get("preset_at_command")).isEqualTo("NORMAL");

        List<Map<String, Object>> attempts = attemptsBySeq(seq);
        assertThat(attempts).hasSize(1);
        Map<String, Object> attempt = attempts.get(0);
        assertThat(attempt.get("status")).isEqualTo("SUCCESS");
        assertThat(attempt.get("http_status")).isEqualTo(202);
        assertThat(attempt.get("position_in_command")).isEqualTo(0);
        assertThat(attempt.get("correlation_id").toString()).isEqualTo(task.correlationId().toString());

        Map<String, Object> audit = onlyAuditRow("RESULT_DELIVERED");
        assertThat(audit.get("actor_kind")).isEqualTo("SYSTEM");
        assertThat(audit.get("actor_owner_account_id")).isNull();
        assertThat(audit.get("preset_at_action")).isEqualTo("NORMAL");
        // WP-04-05: аудит автоматической доставки ссылается на результат и команду.
        assertThat(audit.get("result_seq")).isEqualTo(seq);
        assertThat(audit.get("delivery_command_id")).isEqualTo(command.get("id"));
        assertThat(objectMapper.readTree(audit.get("details").toString()).get("resultSeq").asLong())
                .isEqualTo(seq);
    }

    @Test
    void automaticDeliveriesFollowSequenceOrderAndFailureMessageCarriesErrorText() throws Exception {
        long first = insertResult(UUID.randomUUID(), "SUCCESS", "AUTOMATIC", "PENDING", "NORMAL");
        long second = insertResult(UUID.randomUUID(), "FAILURE", "AUTOMATIC", "PENDING", "EXECUTION_FAILURE");
        String firstResultId = resultResultId(first);
        String secondResultId = resultResultId(second);

        awaitUntil("оба результата доставлены по возрастанию seq", Duration.ofSeconds(10), () ->
                successAttemptsFor(first) == 1 && successAttemptsFor(second) == 1);

        CallbackReceiverServer.CapturedRequest firstRequest = requestForResult(firstResultId);
        CallbackReceiverServer.CapturedRequest secondRequest = requestForResult(secondResultId);
        assertThat(RECEIVER.requests().indexOf(firstRequest))
                .isLessThan(RECEIVER.requests().indexOf(secondRequest));

        JsonNode firstMessage = objectMapper.readTree(firstRequest.body());
        JsonNode secondMessage = objectMapper.readTree(secondRequest.body());
        assertThat(firstMessage.get("sequence").asLong()).isEqualTo(first);
        assertThat(secondMessage.get("sequence").asLong()).isEqualTo(second);
        assertThat(secondMessage.has("payload")).isFalse();
        assertThat(secondMessage.get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(secondMessage.get("errorMessage").asText()).isEqualTo("Ошибка исполнения");
        assertThat(secondMessage.has("correlationId")).isFalse();
        assertThat(secondMessage.get("operationId").isNull()).isTrue();

        List<Long> commands = commandIds();
        assertThat(commands).hasSize(1);
        List<Map<String, Object>> attempts = jdbcTemplate.queryForList("""
                        SELECT result_seq, position_in_command FROM delivery_attempt
                        WHERE delivery_command_id = ? ORDER BY position_in_command
                        """,
                commands.get(0));
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("result_seq")).isEqualTo(first);
        assertThat(attempts.get(1).get("result_seq")).isEqualTo(second);
    }

    @Test
    void scheduledDelayWaitsForDueTimeAndThenDelivers() throws Exception {
        long seq = insertScheduledDelayResult(UUID.randomUUID(), "30 seconds");

        Thread.sleep(900);
        assertThat(successAttemptsFor(seq)).isZero();
        assertThat(deliveryStatus(seq)).isEqualTo("SCHEDULED_DELAY");

        jdbcTemplate.update("UPDATE result SET scheduled_delivery_at = now() WHERE seq = ?", seq);
        awaitUntil("отложенная доставка", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));
        assertThat(successAttemptsFor(seq)).isEqualTo(1);
    }

    @Test
    void heldResultIsDeliveredAutomaticallyAfterReturnToNormal() throws Exception {
        setActivePreset("LOST_RESPONSE_AFTER_EXECUTION");
        long seq = insertResult(UUID.randomUUID(), "SUCCESS", "AUTOMATIC", "HELD",
                "LOST_RESPONSE_AFTER_EXECUTION", null, null, null);

        Thread.sleep(900);
        assertThat(attemptsBySeq(seq)).isEmpty();
        assertThat(deliveryStatus(seq)).isEqualTo("HELD");

        setActivePreset("NORMAL");
        awaitUntil("снятие удержания после NORMAL", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));
        Map<String, Object> audit = onlyAuditRow("RESULT_DELIVERED");
        assertThat(audit.get("preset_at_action")).isEqualTo("NORMAL");
    }

    @Test
    void manualModeResultIsNeverDeliveredAutomatically() throws Exception {
        long seq = insertResult(UUID.randomUUID(), "SUCCESS", "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY");

        Thread.sleep(900);
        assertThat(attemptsBySeq(seq)).isEmpty();
        assertThat(deliveryStatus(seq)).isEqualTo("PENDING");
    }

    @Test
    void temporaryFailureIsRecordedAndDeliveryRecoversWithoutLoss() throws Exception {
        SubmittedTask task = submitTask();
        long seq = resultSeq(task.businessTaskId());
        RECEIVER.respondStatus(503);

        awaitUntil("зафиксирована неуспешная попытка", Duration.ofSeconds(10), () ->
                failureAttemptsFor(seq) > 0);
        assertThat(deliveryStatus(seq)).isEqualTo("PENDING");

        List<Map<String, Object>> failedAttempts = jdbcTemplate.queryForList(
                "SELECT * FROM delivery_attempt WHERE result_seq = ? AND status = 'FAILURE'", seq);
        assertThat(failedAttempts).isNotEmpty();
        Map<String, Object> failure = failedAttempts.get(0);
        assertThat(failure.get("http_status")).isEqualTo(503);
        assertThat(failure.get("error_message").toString()).contains("503");
        assertThat(failure.get("finished_at")).isNotNull();

        RECEIVER.respondStatus(202);
        awaitUntil("восстановление доставки", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));

        List<Map<String, Object>> attempts = attemptsBySeq(seq);
        assertThat(attempts.stream().filter(a -> "FAILURE".equals(a.get("status")))).isNotEmpty();
        assertThat(attempts.stream().filter(a -> "SUCCESS".equals(a.get("status")))).isNotEmpty();
    }

    @Test
    void readTimeoutIsRecordedAsFailureWithoutHttpStatus() throws Exception {
        SubmittedTask task = submitTask();
        long seq = resultSeq(task.businessTaskId());
        RECEIVER.respondWithDelay(2_500);

        awaitUntil("зафиксирован таймаут", Duration.ofSeconds(15), () ->
                failureAttemptsFor(seq) > 0);
        Map<String, Object> failure = jdbcTemplate.queryForMap(
                "SELECT * FROM delivery_attempt WHERE result_seq = ? AND status = 'FAILURE'", seq);
        assertThat(failure.get("http_status")).isNull();
        assertThat(failure.get("error_message").toString()).isNotBlank();
        assertThat(deliveryStatus(seq)).isEqualTo("PENDING");

        RECEIVER.respondWithDelay(0);
        RECEIVER.respondStatus(202);
        awaitUntil("доставка после таймаута", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));
    }

    private CallbackReceiverServer.CapturedRequest requestForResult(String resultId) throws Exception {
        for (CallbackReceiverServer.CapturedRequest request : RECEIVER.requests()) {
            JsonNode body = objectMapper.readTree(request.body());
            if (body.has("resultId") && body.get("resultId").asText().equals(resultId)) {
                return request;
            }
        }
        throw new AssertionError("Нет callback для результата " + resultId);
    }

    private long resultSeq(UUID businessTaskId) {
        Long seq = jdbcTemplate.queryForObject("""
                        SELECT r.seq FROM result r JOIN external_task t ON t.id = r.task_id
                        WHERE t.business_task_id = ?
                        """,
                Long.class, businessTaskId);
        assertThat(seq).isNotNull();
        return seq;
    }

    private String deliveryStatus(long seq) {
        return jdbcTemplate.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                String.class, seq);
    }

    private long successAttemptsFor(long seq) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ? AND status = 'SUCCESS'",
                Long.class, seq);
        return count == null ? 0 : count;
    }

    private long failureAttemptsFor(long seq) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ? AND status = 'FAILURE'",
                Long.class, seq);
        return count == null ? 0 : count;
    }

    private List<Map<String, Object>> attemptsBySeq(long seq) {
        return jdbcTemplate.queryForList("SELECT * FROM delivery_attempt WHERE result_seq = ? ORDER BY id", seq);
    }

    private List<Long> commandIds() {
        return jdbcTemplate.queryForList("SELECT id FROM delivery_command ORDER BY id", Long.class);
    }

    private Map<String, Object> onlyCommand() {
        List<Map<String, Object>> commands = jdbcTemplate.queryForList("SELECT * FROM delivery_command");
        assertThat(commands).hasSize(1);
        return commands.get(0);
    }

    private Map<String, Object> onlyAuditRow(String action) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT * FROM external_audit WHERE action = ?", action);
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }
}
