package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.callback.CallbackReceiverServer;
import com.secreate.emulator.callback.CallbackTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-04-10 создания исправленного результата против
 * реальной PostgreSQL и независимого HTTP-получателя callback: оба исхода,
 * явный occurredAt (включая более ранний, чем прежнее сообщение), новый
 * resultId и монотонный sequence без повторного бизнес-исполнения, правила
 * доставки активного пресета через существующие сервисы, Idempotency-Key
 * (повтор, конфликт тела, гонка), append-only аудит и права доступа.
 */
class CorrectedResultApiTest extends CallbackTestBase {

    private static final Instant EARLIER_THAN_PREVIOUS = Instant.parse("2026-01-05T10:15:30Z");

    @Test
    void correctedSuccessAfterFailedExecutionCreatesNewRecordAndDeliversAutomatically() throws Exception {
        setActivePreset("EXECUTION_FAILURE");
        SubmittedTask task = submitTask();
        awaitUntil("автодоставка первичного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(onlyResultStatus(task.businessTaskId())));
        long originalSeq = onlyResultSeq(task.businessTaskId());
        Map<String, Object> originalRow = resultRow(originalSeq);
        long executionsBefore = count("execution");
        String cookie = ownerCookie();
        String key = key();

        ResponseEntity<String> response = create(cookie, key, task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                        + "\"occurredAt\":\"" + EARLIER_THAN_PREVIOUS + "\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("resultId", "businessTaskId", "outcome", "source", "occurredAt",
                        "sequence");
        String correctedId = body.get("resultId").asText();
        assertThat(correctedId).isNotEqualTo(resultResultId(originalSeq));
        assertThat(body.get("businessTaskId").asText()).isEqualTo(task.businessTaskId().toString());
        assertThat(body.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(body.get("source").asText()).isEqualTo("CORRECTED");
        assertThat(OffsetDateTime.parse(body.get("occurredAt").asText()).toInstant())
                .isEqualTo(EARLIER_THAN_PREVIOUS);
        long correctedSeq = body.get("sequence").asLong();
        assertThat(correctedSeq).isGreaterThan(originalSeq);

        // Новая запись журнала: без исходной операции, с автором-владельцем и снапшотом пресета.
        Map<String, Object> correctedRow = resultRow(correctedSeq);
        assertThat(correctedRow.get("source")).isEqualTo("CORRECTED");
        assertThat(correctedRow.get("origin_operation_id")).isNull();
        assertThat(correctedRow.get("created_by_owner_account_id")).isEqualTo(ownerId());
        assertThat(correctedRow.get("created_under_preset")).isEqualTo("EXECUTION_FAILURE");
        assertThat(correctedRow.get("delivery_mode")).isEqualTo("AUTOMATIC");
        assertThat(((UUID) correctedRow.get("result_id")).toString()).isEqualTo(correctedId);
        assertThat(occurredAt(correctedRow)).isEqualTo(EARLIER_THAN_PREVIOUS);
        // Явный occurredAt раньше прежнего сообщения — воспроизведение задержанного результата.
        assertThat(occurredAt(correctedRow)).isBefore(occurredAt(originalRow));

        // Бизнес-исполнение не повторялось, прежний результат не изменился.
        assertThat(count("execution")).isEqualTo(executionsBefore);
        assertThat(count("result")).isEqualTo(2);
        assertThat(resultRow(originalSeq)).isEqualTo(originalRow);

        // Внешнее задание ссылается на актуальный результат, его исход — успех.
        Map<String, Object> taskRow = jdbcTemplate.queryForMap(
                "SELECT status, latest_result_seq FROM external_task WHERE business_task_id = ?",
                task.businessTaskId());
        assertThat(taskRow.get("status")).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(((Number) taskRow.get("latest_result_seq")).longValue()).isEqualTo(correctedSeq);

        // Аудит создания: автор-владелец, время, пресет и ссылка на новый результат.
        List<Map<String, Object>> created = auditRows("CORRECTED_RESULT_CREATED");
        assertThat(created).hasSize(1);
        Map<String, Object> audit = created.get(0);
        assertThat(audit.get("actor_kind")).isEqualTo("USER");
        assertThat(audit.get("actor_owner_account_id")).isEqualTo(ownerId());
        assertThat(audit.get("preset_at_action")).isEqualTo("EXECUTION_FAILURE");
        assertThat(((Number) audit.get("result_seq")).longValue()).isEqualTo(correctedSeq);
        assertThat(audit.get("occurred_at")).isNotNull();

        // Ключ хранит побайтовый снапшот ответа и ссылку на созданный результат.
        Map<String, Object> claim = onlyCreateClaim();
        assertThat(((Number) claim.get("created_result_seq")).longValue()).isEqualTo(correctedSeq);
        assertThat(objectMapper.readTree(claim.get("response_snapshot").toString()))
                .isEqualTo(objectMapper.readTree(response.getBody()));

        // Обычное правило пресета: автоматическая доставка существующим диспетчером.
        awaitUntil("автодоставка исправленного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(correctedSeq)));
        JsonNode message = receiverMessage(correctedId);
        assertThat(message.get("businessTaskId").asText()).isEqualTo(task.businessTaskId().toString());
        assertThat(message.get("source").asText()).isEqualTo("CORRECTED");
        assertThat(message.get("operationId").isNull()).isTrue();
        assertThat(message.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(message.get("payload").get("corrected").asBoolean()).isTrue();
        assertThat(OffsetDateTime.parse(message.get("occurredAt").asText()).toInstant())
                .isEqualTo(EARLIER_THAN_PREVIOUS);
        assertThat(message.get("sequence").asLong()).isEqualTo(correctedSeq);
        assertThat(message.has("correlationId")).isFalse();
        assertThat(auditRows("RESULT_DELIVERED")).anySatisfy(row ->
                assertThat(((Number) row.get("result_seq")).longValue()).isEqualTo(correctedSeq));

        // Read-only журнал результатов консоли показывает исправленный результат.
        JsonNode journal = getOk("/management/api/results?source=CORRECTED&businessTaskId="
                + task.businessTaskId());
        assertThat(journal.get("totalElements").asLong()).isEqualTo(1);
        assertThat(journal.get("content").get(0).get("resultId").asText()).isEqualTo(correctedId);
    }

    @Test
    void correctedFailureAfterSuccessfulExecutionReplacesActualOutcome() throws Exception {
        SubmittedTask task = submitTask();
        awaitUntil("автодоставка первичного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(onlyResultStatus(task.businessTaskId())));
        Map<String, Object> originalRow = resultRow(onlyResultSeq(task.businessTaskId()));
        String cookie = ownerCookie();

        ResponseEntity<String> response = create(cookie, key(), task.businessTaskId(),
                "{\"outcome\":\"FAILURE\",\"errorMessage\":\"Внешняя система не смогла завершить операцию\","
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(body.get("source").asText()).isEqualTo("CORRECTED");
        long correctedSeq = body.get("sequence").asLong();
        Map<String, Object> correctedRow = resultRow(correctedSeq);
        assertThat(correctedRow.get("outcome")).isEqualTo("FAILURE");
        assertThat(correctedRow.get("payload")).isNull();
        assertThat(correctedRow.get("error_message"))
                .isEqualTo("Внешняя система не смогла завершить операцию");
        assertThat(count("execution")).isEqualTo(1);
        assertThat(resultRow(onlyResultSeqExcluding(correctedSeq))).isEqualTo(originalRow);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM external_task WHERE business_task_id = ?",
                String.class, task.businessTaskId())).isEqualTo("EXECUTION_FAILED");

        awaitUntil("автодоставка ошибки исполнения", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(correctedSeq)));
        JsonNode message = receiverMessage(body.get("resultId").asText());
        assertThat(message.get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(message.get("errorMessage").asText())
                .isEqualTo("Внешняя система не смогла завершить операцию");
        assertThat(message.has("payload")).isFalse();
    }

    @Test
    void creationIsRejectedUntilExecutionCompletesAndUnknownTaskIs404() throws Exception {
        String cookie = ownerCookie();
        String key = key();
        UUID businessTaskId = UUID.randomUUID();
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}";

        // Задание с временным отказом: контакт был, исполнение не начиналось.
        setActivePreset("UNAVAILABLE");
        submitExpecting(businessTaskId, UUID.randomUUID(), 503);
        ResponseEntity<String> notCompleted = create(cookie, key, businessTaskId, body);
        assertThat(notCompleted.getStatusCode().value()).isEqualTo(409);
        JsonNode conflict = objectMapper.readTree(notCompleted.getBody());
        assertThat(conflict.get("code").asText()).isEqualTo("CONFLICT");
        assertThat(conflict.get("message").asText()).contains("ещё не завершено");
        assertThat(conflict.get("path").asText())
                .isEqualTo("/management/api/tasks/" + businessTaskId + "/results");
        assertThat(count("result")).isZero();
        assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isZero();
        assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isZero();

        ResponseEntity<String> unknown = create(cookie, key(), UUID.randomUUID(), body);
        assertThat(unknown.getStatusCode().value()).isEqualTo(404);
        JsonNode notFound = objectMapper.readTree(unknown.getBody());
        assertThat(notFound.get("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(count("result")).isZero();

        // Ключ не расходован: после завершённого исполнения тот же ключ и тело принимаются.
        setActivePreset("NORMAL");
        submitTask(businessTaskId, UUID.randomUUID(), UUID.randomUUID());
        ResponseEntity<String> accepted = create(cookie, key, businessTaskId, body);
        assertThat(accepted.getStatusCode().value()).isEqualTo(201);
        assertThat(count("result")).isEqualTo(2);
        assertThat(count("execution")).isEqualTo(1);
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void sameKeyReplayReturnsSnapshotAndDifferentBodyConflicts() throws Exception {
        SubmittedTask task = submitTask();
        String cookie = ownerCookie();
        String key = key();
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}";

        ResponseEntity<String> first = create(cookie, key, task.businessTaskId(), body);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        long auditCountBefore = count("external_audit");

        ResponseEntity<String> replay = create(cookie, key, task.businessTaskId(), body);
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(count("result")).isEqualTo(2);
        assertThat(count("execution")).isEqualTo(1);
        assertThat(count("external_audit")).isEqualTo(auditCountBefore);
        assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isEqualTo(1);
        assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isEqualTo(1);

        ResponseEntity<String> conflict = create(cookie, key, task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":false},"
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}");
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(objectMapper.readTree(conflict.getBody()).get("code").asText())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("result")).isEqualTo(2);
        assertThat(count("external_audit")).isEqualTo(auditCountBefore);
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void newKeyCreatesAnotherCorrectedResultWithoutReexecution() throws Exception {
        SubmittedTask task = submitTask();
        String cookie = ownerCookie();
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}";

        ResponseEntity<String> first = create(cookie, key(), task.businessTaskId(), body);
        ResponseEntity<String> second = create(cookie, key(), task.businessTaskId(), body);

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        JsonNode firstBody = objectMapper.readTree(first.getBody());
        JsonNode secondBody = objectMapper.readTree(second.getBody());
        assertThat(secondBody.get("resultId").asText()).isNotEqualTo(firstBody.get("resultId").asText());
        assertThat(secondBody.get("sequence").asLong()).isGreaterThan(firstBody.get("sequence").asLong());
        assertThat(countWhere("result", "source = 'CORRECTED'")).isEqualTo(2);
        assertThat(count("execution")).isEqualTo(1);
        assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isEqualTo(2);
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void manualDeliveryPresetKeepsCorrectedResultPendingUntilManualRelease() throws Exception {
        SubmittedTask task = submitTask();
        awaitUntil("автодоставка первичного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(onlyResultStatus(task.businessTaskId())));
        setActivePreset("MANUAL_RESULT_DELIVERY");
        String cookie = ownerCookie();

        ResponseEntity<String> response = create(cookie, key(), task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        String correctedId = objectMapper.readTree(response.getBody()).get("resultId").asText();
        long correctedSeq = objectMapper.readTree(response.getBody()).get("sequence").asLong();
        Map<String, Object> row = resultRow(correctedSeq);
        assertThat(row.get("delivery_mode")).isEqualTo("MANUAL");
        assertThat(row.get("delivery_status")).isEqualTo("PENDING");
        assertThat(row.get("created_under_preset")).isEqualTo("MANUAL_RESULT_DELIVERY");

        // Ожидание ручной доставки: автоматических попыток нет.
        Thread.sleep(900);
        assertThat(attemptsFor(correctedSeq)).isZero();
        assertThat(deliveryStatus(correctedSeq)).isEqualTo("PENDING");

        // Ручной release существующим сервисом, включая намеренный повтор ID.
        ResponseEntity<String> release = release(cookie, "release-" + key(),
                "[\"" + correctedId + "\",\"" + correctedId + "\"]");
        assertThat(release.getStatusCode().value()).isEqualTo(200);
        awaitUntil("ручная доставка исправленного результата", Duration.ofSeconds(10),
                () -> successAttemptsFor(correctedSeq) == 2);
        assertThat(deliveryStatus(correctedSeq)).isEqualTo("DELIVERED");
        // Ручная доставка фиксируется RESULTS_RELEASED; системного RESULT_DELIVERED для неё нет.
        assertThat(countWhere("external_audit", "action = 'RESULTS_RELEASED'")).isEqualTo(1);
        assertThat(countWhere("external_audit",
                "action = 'RESULT_DELIVERED' AND result_seq = " + correctedSeq)).isZero();
    }

    @Test
    void lostResponsePresetHoldsCorrectedCallbackUntilNormal() throws Exception {
        SubmittedTask task = submitTask();
        awaitUntil("автодоставка первичного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(onlyResultStatus(task.businessTaskId())));
        setActivePreset("LOST_RESPONSE_AFTER_EXECUTION");
        String cookie = ownerCookie();

        ResponseEntity<String> response = create(cookie, key(), task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        long correctedSeq = objectMapper.readTree(response.getBody()).get("sequence").asLong();
        assertThat(resultRow(correctedSeq).get("delivery_status")).isEqualTo("HELD");
        Thread.sleep(900);
        assertThat(attemptsFor(correctedSeq)).isZero();

        // Выбор NORMAL снимает удержание: существующий диспетчер доставляет результат.
        setActivePreset("NORMAL");
        awaitUntil("доставка после выбора NORMAL", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(correctedSeq)));
        assertThat(successAttemptsFor(correctedSeq)).isEqualTo(1);
    }

    @Test
    void delayedPresetSchedulesCorrectedDeliveryInTenSeconds() throws Exception {
        SubmittedTask task = submitTask();
        awaitUntil("автодоставка первичного результата", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(onlyResultStatus(task.businessTaskId())));
        setActivePreset("DELAYED_RESULT_10S");
        String cookie = ownerCookie();

        ResponseEntity<String> response = create(cookie, key(), task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        long correctedSeq = objectMapper.readTree(response.getBody()).get("sequence").asLong();
        Map<String, Object> row = resultRow(correctedSeq);
        assertThat(row.get("delivery_status")).isEqualTo("SCHEDULED_DELAY");
        OffsetDateTime scheduledAt = jdbcTemplate.queryForObject(
                "SELECT scheduled_delivery_at FROM result WHERE seq = ?", OffsetDateTime.class, correctedSeq);
        OffsetDateTime createdAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM result WHERE seq = ?", OffsetDateTime.class, correctedSeq);
        assertThat(scheduledAt.toInstant()).isEqualTo(createdAt.toInstant().plusSeconds(10));

        Thread.sleep(900);
        assertThat(attemptsFor(correctedSeq)).isZero();

        // Наступление срока (в тесте — переносом плана, как в AutomaticCallbackDispatchTest).
        jdbcTemplate.update("UPDATE result SET scheduled_delivery_at = now() WHERE seq = ?", correctedSeq);
        awaitUntil("отложенная автодоставка", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(correctedSeq)));
        assertThat(successAttemptsFor(correctedSeq)).isEqualTo(1);
    }

    @Test
    void validationRejectsMalformedCommandsWithoutConsumingKey() throws Exception {
        SubmittedTask task = submitTask();
        String cookie = ownerCookie();
        String key = key();
        List<String> invalidBodies = List.of(
                "{\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"SUCCEEDED\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"SUCCESS\",\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"SUCCESS\",\"payload\":[1],\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"errorMessage\":\"лишнее\","
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"FAILURE\",\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"FAILURE\",\"errorMessage\":\" \",\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"FAILURE\",\"errorMessage\":\"ошибка\",\"payload\":{\"a\":1},"
                        + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}",
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1}}",
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"не-дата\"}",
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\","
                        + "\"unexpected\":true}");

        for (String invalid : invalidBodies) {
            ResponseEntity<String> response = create(cookie, key, task.businessTaskId(), invalid);
            assertThat(response.getStatusCode().value()).as("тело %s", invalid).isEqualTo(400);
            JsonNode error = objectMapper.readTree(response.getBody());
            assertThat(error.get("code").asText()).as("тело %s", invalid).isEqualTo("VALIDATION_ERROR");
            assertNoStackTrace(response.getBody());
        }
        ResponseEntity<String> invalidPath = create(cookie, key, "не-uuid",
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}");
        assertThat(invalidPath.getStatusCode().value()).isEqualTo(400);
        assertThat(objectMapper.readTree(invalidPath.getBody()).get("code").asText())
                .isEqualTo("VALIDATION_ERROR");

        assertThat(count("result")).isEqualTo(1);
        assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isZero();
        assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isZero();

        // Ключ не расходован ошибками валидации: корректная команда с тем же ключом принимается.
        ResponseEntity<String> valid = create(cookie, key, task.businessTaskId(),
                "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}");
        assertThat(valid.getStatusCode().value()).isEqualTo(201);
        assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isEqualTo(1);
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void anonymousAndForeignCredentialsAreRejected() {
        SubmittedTask task = submitTask();
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}";

        ResponseEntity<String> anonymous = create(null, key(), task.businessTaskId(), body);
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);
        assertThat(anonymous.getBody()).contains("\"code\":\"UNAUTHORIZED\"");
        assertNoStackTrace(anonymous.getBody());

        ResponseEntity<String> internalCookie = create("SECREATE_SESSION=internal-session", key(),
                task.businessTaskId(), body);
        assertThat(internalCookie.getStatusCode().value()).isEqualTo(401);

        // Сервисный токен технического обмена не открывает управляющий API владельца.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        headers.set("Idempotency-Key", key());
        ResponseEntity<String> serviceToken = restTemplate.postForEntity(
                "/management/api/tasks/" + task.businessTaskId() + "/results",
                new HttpEntity<>(body, headers), String.class);
        assertThat(serviceToken.getStatusCode().value()).isEqualTo(401);

        assertThat(count("result")).isEqualTo(1);
        assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isZero();
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void missingIdempotencyKeyIsValidationError() {
        SubmittedTask task = submitTask();
        String cookie = ownerCookie();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"a\":1},\"occurredAt\":\"2026-12-09T09:00:00Z\"}";

        ResponseEntity<String> missing = restTemplate.postForEntity(
                "/management/api/tasks/" + task.businessTaskId() + "/results",
                new HttpEntity<>(body, headers), String.class);
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(missing.getBody()).contains("\"code\":\"VALIDATION_ERROR\"");

        headers.set("Idempotency-Key", " ");
        ResponseEntity<String> blank = restTemplate.postForEntity(
                "/management/api/tasks/" + task.businessTaskId() + "/results",
                new HttpEntity<>(body, headers), String.class);
        assertThat(blank.getStatusCode().value()).isEqualTo(400);

        assertThat(count("result")).isEqualTo(1);
        assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isZero();
        awaitNoPendingAutomaticDeliveries();
    }

    @Test
    void concurrentSameKeyRequestsCreateSingleResult() throws Exception {
        SubmittedTask task = submitTask();
        String cookie = ownerCookie();
        String key = key();
        String body = "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                + "\"occurredAt\":\"2026-12-09T09:00:00Z\"}";
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            Future<ResponseEntity<String>> first = pool.submit(
                    () -> createAfter(cookie, key, task.businessTaskId(), body, ready));
            Future<ResponseEntity<String>> second = pool.submit(
                    () -> createAfter(cookie, key, task.businessTaskId(), body, ready));
            ready.await();

            ResponseEntity<String> firstResponse = first.get();
            ResponseEntity<String> secondResponse = second.get();

            assertThat(firstResponse.getStatusCode().value()).isEqualTo(201);
            assertThat(secondResponse.getStatusCode().value()).isEqualTo(201);
            assertThat(secondResponse.getBody()).isEqualTo(firstResponse.getBody());
            assertThat(count("result")).isEqualTo(2);
            assertThat(count("execution")).isEqualTo(1);
            assertThat(countWhere("external_audit", "action = 'CORRECTED_RESULT_CREATED'")).isEqualTo(1);
            assertThat(countWhere("idempotency_key", "endpoint = 'RESULT_CREATE'")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        awaitNoPendingAutomaticDeliveries();
    }

    // --- helpers ---

    /** Отправка задания с ожидаемым HTTP-статусом (для отказов пресетов). */
    private void submitExpecting(UUID businessTaskId, UUID operationId, int expectedStatus) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        String body = "{\"businessTaskId\":\"" + businessTaskId + "\",\"operationId\":\"" + operationId
                + "\",\"title\":\"Название\",\"description\":\"Описание\"}";
        ResponseEntity<String> response = restTemplate.postForEntity(
                "/external-api/tasks", new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(expectedStatus);
    }

    /**
     * Завершение фоновых автодоставок перед концом теста: очистка журналов
     * следующего теста не должна гоняться с транзакциями планировщика
     * (дисциплина CallbackTestBase — тест не оставляет автодоставку в полёте).
     */
    private void awaitNoPendingAutomaticDeliveries() {
        awaitUntil("завершение автоматических доставок", Duration.ofSeconds(10), () -> {
            Long pending = jdbcTemplate.queryForObject("""
                            SELECT count(*) FROM result
                            WHERE delivery_mode = 'AUTOMATIC' AND delivery_status = 'PENDING'
                            """,
                    Long.class);
            return pending != null && pending == 0;
        });
    }

    private ResponseEntity<String> createAfter(String cookie, String key, UUID businessTaskId, String body,
                                               CountDownLatch ready) throws InterruptedException {
        ready.countDown();
        ready.await();
        return create(cookie, key, businessTaskId, body);
    }

    private ResponseEntity<String> create(String sessionCookie, String idempotencyKey, Object businessTaskId,
                                          String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (sessionCookie != null) {
            headers.set(HttpHeaders.COOKIE, sessionCookie);
        }
        headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.postForEntity("/management/api/tasks/" + businessTaskId + "/results",
                new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> release(String sessionCookie, String idempotencyKey, String resultIdsJson) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, sessionCookie);
        headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.postForEntity("/management/api/results/release",
                new HttpEntity<>("{\"resultIds\":" + resultIdsJson + "}", headers), String.class);
    }

    private JsonNode getOk(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, ownerCookie());
        ResponseEntity<String> response = restTemplate.exchange(path,
                org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        try {
            return objectMapper.readTree(response.getBody());
        } catch (Exception exception) {
            throw new IllegalStateException("Ответ не является JSON: " + response.getBody(), exception);
        }
    }

    /** Сообщение получателю по resultId (ожидание — доставка асинхронная). */
    private JsonNode receiverMessage(String resultId) throws Exception {
        awaitUntil("callback результата " + resultId, Duration.ofSeconds(10), () -> {
            for (CallbackReceiverServer.CapturedRequest request : RECEIVER.requests()) {
                JsonNode body = objectMapper.readTree(request.body());
                if (body.has("resultId") && body.get("resultId").asText().equals(resultId)) {
                    return true;
                }
            }
            return false;
        });
        for (CallbackReceiverServer.CapturedRequest request : RECEIVER.requests()) {
            JsonNode body = objectMapper.readTree(request.body());
            if (body.has("resultId") && body.get("resultId").asText().equals(resultId)) {
                return body;
            }
        }
        throw new AssertionError("Сообщение результата не найдено: " + resultId);
    }

    private long onlyResultSeq(UUID businessTaskId) {
        List<Long> seqs = jdbcTemplate.queryForList("""
                        SELECT r.seq FROM result r JOIN external_task t ON t.id = r.task_id
                        WHERE t.business_task_id = ? ORDER BY r.seq
                        """,
                Long.class, businessTaskId);
        assertThat(seqs).hasSize(1);
        return seqs.get(0);
    }

    private long onlyResultSeqExcluding(long seq) {
        List<Long> seqs = jdbcTemplate.queryForList(
                "SELECT seq FROM result WHERE seq <> ? ORDER BY seq", Long.class, seq);
        assertThat(seqs).hasSize(1);
        return seqs.get(0);
    }

    private String onlyResultStatus(UUID businessTaskId) {
        return jdbcTemplate.queryForObject("""
                        SELECT r.delivery_status FROM result r JOIN external_task t ON t.id = r.task_id
                        WHERE t.business_task_id = ?
                        """,
                String.class, businessTaskId);
    }

    private Map<String, Object> resultRow(long seq) {
        return jdbcTemplate.queryForMap("SELECT * FROM result WHERE seq = ?", seq);
    }

    private String deliveryStatus(long seq) {
        return jdbcTemplate.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                String.class, seq);
    }

    private long attemptsFor(long seq) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ?", Long.class, seq);
        return value == null ? 0 : value;
    }

    private long successAttemptsFor(long seq) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ? AND status = 'SUCCESS'",
                Long.class, seq);
        return value == null ? 0 : value;
    }

    private List<Map<String, Object>> auditRows(String action) {
        return jdbcTemplate.queryForList("SELECT * FROM external_audit WHERE action = ? ORDER BY id", action);
    }

    private Map<String, Object> onlyCreateClaim() {
        List<Map<String, Object>> claims = jdbcTemplate.queryForList(
                "SELECT * FROM idempotency_key WHERE endpoint = 'RESULT_CREATE'");
        assertThat(claims).hasSize(1);
        return claims.get(0);
    }

    private Long ownerId() {
        return jdbcTemplate.queryForObject("SELECT id FROM owner_account WHERE login = 'owner'", Long.class);
    }

    private long count(String table) {
        Long value = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return value == null ? 0 : value;
    }

    private long countWhere(String table, String condition) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + condition, Long.class);
        return value == null ? 0 : value;
    }

    private static Instant occurredAt(Map<String, Object> row) {
        Object value = row.get("occurred_at");
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }
        return ((OffsetDateTime) value).toInstant();
    }

    private String ownerCookie() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> login = restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"owner\",\"password\":\"owner-password\"}", headers), String.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = login.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет cookie сессии владельца"));
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static String key() {
        return "corrected-test-" + UUID.randomUUID();
    }

    private static void assertNoStackTrace(String body) {
        assertThat(body)
                .doesNotContain("\"trace\"")
                .doesNotContain("Exception")
                .doesNotContain("at com.secreate");
    }
}