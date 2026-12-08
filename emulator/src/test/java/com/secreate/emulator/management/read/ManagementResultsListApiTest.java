package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /management/api/results: журнал исходящих результатов со сводкой
 * доставки (контрактные ResultEntry/DeliveryInfo): первичные и исправленные
 * результаты, operationId null для CORRECTED, дубли попыток в счётчике,
 * фильтры по заданию/исходу/происхождению/состоянию доставки, пагинация и
 * сортировки sequence/occurredAt/resultId; доступ только владельцу; чтение
 * не меняет журналы.
 */
class ManagementResultsListApiTest extends ManagementReadTestSupport {

    @Test
    void emptyPageForTaskWithoutResults() {
        UUID businessTaskId = UUID.randomUUID();
        insertTask(businessTaskId, "Журнал результатов", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 10, 0, 0, 0, ZoneOffset.UTC));

        JsonNode page = getOk("/management/api/results?businessTaskId=" + businessTaskId);

        assertThat(page.get("content")).isEmpty();
        assertThat(page.get("page").asInt()).isEqualTo(0);
        assertThat(page.get("size").asInt()).isEqualTo(20);
        assertThat(page.get("totalElements").asLong()).isZero();
        assertThat(page.get("totalPages").asInt()).isZero();
    }

    @Test
    void rowsExposeContractFieldsAttemptsAndDuplicates() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Результаты-A", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 11, 0, 0, 0, ZoneOffset.UTC));
        long operationPk = insertOperation(operationId, taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 11, 1, 0, 0, ZoneOffset.UTC), null);
        UUID deliveredResultId = UUID.randomUUID();
        long deliveredSeq = insertResult(deliveredResultId, taskId, operationPk, "SUCCESS", "DELIVERED",
                OffsetDateTime.of(2026, 12, 8, 11, 2, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 2, 0, 0, ZoneOffset.UTC));
        long commandId = insertCommand("AUTOMATIC", "[]", null, "NORMAL");
        insertAttempt(commandId, 0, deliveredSeq, "FAILURE",
                OffsetDateTime.of(2026, 12, 8, 11, 3, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 3, 1, 0, ZoneOffset.UTC), 503, "Основной backend ответил статусом 503");
        insertAttempt(commandId, 1, deliveredSeq, "SUCCESS",
                OffsetDateTime.of(2026, 12, 8, 11, 4, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 4, 1, 0, ZoneOffset.UTC), 202, null);
        // Намеренный дубль доставки того же результата — новая команда, новая попытка.
        long duplicateCommandId = insertCommand("MANUAL", "[\"" + deliveredResultId + "\"]",
                ownerAccountId(), "NORMAL");
        insertAttempt(duplicateCommandId, 0, deliveredSeq, "SUCCESS",
                OffsetDateTime.of(2026, 12, 8, 11, 5, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 5, 1, 0, ZoneOffset.UTC), 202, null);

        UUID pendingResultId = UUID.randomUUID();
        insertResult(pendingResultId, taskId, operationPk, "FAILURE", "PENDING",
                OffsetDateTime.of(2026, 12, 8, 11, 6, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 6, 0, 0, ZoneOffset.UTC));

        UUID correctedResultId = UUID.randomUUID();
        long correctedSeq = insertCorrectedResult(correctedResultId, taskId, "SUCCESS", "HELD",
                OffsetDateTime.of(2026, 12, 8, 11, 7, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 11, 7, 0, 0, ZoneOffset.UTC));

        JsonNode page = getOk("/management/api/results?businessTaskId=" + businessTaskId + "&size=100");
        assertThat(page.get("totalElements").asLong()).isEqualTo(3);

        JsonNode delivered = findByResultId(page, deliveredResultId);
        assertThat(delivered.get("sequence").asLong()).isEqualTo(deliveredSeq);
        assertThat(delivered.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(delivered.get("operationId").asText()).isEqualTo(operationId.toString());
        assertThat(delivered.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(delivered.get("source").asText()).isEqualTo("EXECUTION");
        assertThat(OffsetDateTime.parse(delivered.get("occurredAt").asText()).toInstant())
                .isEqualTo(OffsetDateTime.of(2026, 12, 8, 11, 2, 0, 0, ZoneOffset.UTC).toInstant());
        JsonNode delivery = delivered.get("delivery");
        assertThat(delivery.get("status").asText()).isEqualTo("DELIVERED");
        assertThat(delivery.get("attempts").asLong()).isEqualTo(3);
        assertThat(OffsetDateTime.parse(delivery.get("lastAttemptAt").asText()).toInstant())
                .isEqualTo(OffsetDateTime.of(2026, 12, 8, 11, 5, 0, 0, ZoneOffset.UTC).toInstant());
        assertThat(OffsetDateTime.parse(delivery.get("deliveredAt").asText()).toInstant())
                .isEqualTo(OffsetDateTime.of(2026, 12, 8, 11, 5, 1, 0, ZoneOffset.UTC).toInstant());

        JsonNode pending = findByResultId(page, pendingResultId);
        assertThat(pending.get("delivery").get("status").asText()).isEqualTo("PENDING");
        assertThat(pending.get("delivery").get("attempts").asLong()).isZero();
        assertThat(pending.get("delivery").get("lastAttemptAt").isNull()).isTrue();
        assertThat(pending.get("delivery").get("deliveredAt").isNull()).isTrue();
        assertThat(pending.get("outcome").asText()).isEqualTo("FAILURE");

        JsonNode corrected = findByResultId(page, correctedResultId);
        assertThat(corrected.get("sequence").asLong()).isEqualTo(correctedSeq);
        assertThat(corrected.get("operationId").isNull())
                .as("operationId равен null для исправленного результата").isTrue();
        assertThat(corrected.get("source").asText()).isEqualTo("CORRECTED");
        assertThat(corrected.get("delivery").get("status").asText()).isEqualTo("HELD");
        assertThat(corrected.get("delivery").get("attempts").asLong()).isZero();

        for (JsonNode row : page.get("content")) {
            assertThat(row.properties()).extracting(Map.Entry::getKey)
                    .as("поля ResultEntry без additionalProperties")
                    .containsExactlyInAnyOrder("sequence", "resultId", "businessTaskId", "operationId",
                            "outcome", "source", "occurredAt", "delivery");
            assertThat(row.get("delivery").properties()).extracting(Map.Entry::getKey)
                    .containsExactlyInAnyOrder("status", "attempts", "lastAttemptAt", "deliveredAt");
        }
    }

    @Test
    void filtersByOutcomeSourceAndDeliveryStatus() {
        UUID firstTask = UUID.randomUUID();
        UUID secondTask = UUID.randomUUID();
        long firstTaskId = insertTask(firstTask, "Фильтры-A", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 12, 0, 0, 0, ZoneOffset.UTC));
        long secondTaskId = insertTask(secondTask, "Фильтры-B", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 12, 1, 0, 0, ZoneOffset.UTC));
        long operationPkA = insertOperation(UUID.randomUUID(), firstTaskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 12, 2, 0, 0, ZoneOffset.UTC), null);
        long operationPkB = insertOperation(UUID.randomUUID(), secondTaskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 12, 3, 0, 0, ZoneOffset.UTC), null);
        insertResult(UUID.randomUUID(), firstTaskId, operationPkA, "SUCCESS", "DELIVERED",
                OffsetDateTime.of(2026, 12, 8, 12, 4, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 12, 4, 0, 0, ZoneOffset.UTC));
        insertResult(UUID.randomUUID(), firstTaskId, operationPkA, "FAILURE", "PENDING",
                OffsetDateTime.of(2026, 12, 8, 12, 5, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 12, 5, 0, 0, ZoneOffset.UTC));
        insertCorrectedResult(UUID.randomUUID(), secondTaskId, "SUCCESS", "HELD",
                OffsetDateTime.of(2026, 12, 8, 12, 6, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 8, 12, 6, 0, 0, ZoneOffset.UTC));

        JsonNode byTask = getOk("/management/api/results?businessTaskId=" + firstTask + "&size=100");
        assertThat(byTask.get("totalElements").asLong()).isEqualTo(2);
        for (JsonNode row : byTask.get("content")) {
            assertThat(row.get("businessTaskId").asText()).isEqualTo(firstTask.toString());
        }

        JsonNode byOutcome = getOk("/management/api/results?outcome=FAILURE&size=100");
        long expectedFailures = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM result WHERE outcome = 'FAILURE'", Long.class);
        assertThat(byOutcome.get("totalElements").asLong()).isEqualTo(expectedFailures);
        for (JsonNode row : byOutcome.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("FAILURE");
        }

        JsonNode bySource = getOk("/management/api/results?source=CORRECTED&size=100");
        long expectedCorrected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM result WHERE source = 'CORRECTED'", Long.class);
        assertThat(bySource.get("totalElements").asLong()).isEqualTo(expectedCorrected);
        assertThat(bySource.get("content").findValuesAsText("businessTaskId"))
                .contains(secondTask.toString());
        for (JsonNode row : bySource.get("content")) {
            assertThat(row.get("source").asText()).isEqualTo("CORRECTED");
        }

        JsonNode byDeliveryStatus = getOk("/management/api/results?deliveryStatus=HELD&size=100");
        assertThat(byDeliveryStatus.get("totalElements").asLong())
                .isEqualTo(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM result WHERE delivery_status = 'HELD'", Long.class));
        for (JsonNode row : byDeliveryStatus.get("content")) {
            assertThat(row.get("delivery").get("status").asText()).isEqualTo("HELD");
        }

        JsonNode combined = getOk("/management/api/results?businessTaskId=" + firstTask
                + "&outcome=SUCCESS&source=EXECUTION&deliveryStatus=DELIVERED");
        assertThat(combined.get("totalElements").asLong()).isEqualTo(1);
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "businessTaskId=not-a-uuid",
                "outcome=UNKNOWN_OUTCOME",
                "source=MANUAL",
                "deliveryStatus=LOST",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=sequence,sideways",
                "sort=sqlInjection,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/management/api/results?" + query, ownerCookie());
            assertThat(response.getStatusCode()).as("GET /management/api/results?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /management/api/results?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Сортировка результатов", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 13, 0, 0, 0, ZoneOffset.UTC));
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 13, 1, 0, 0, ZoneOffset.UTC), null);
        for (int minute = 2; minute <= 4; minute++) {
            insertResult(UUID.randomUUID(), taskId, operationPk, "SUCCESS", "PENDING",
                    OffsetDateTime.of(2026, 12, 8, 13, minute, 0, 0, ZoneOffset.UTC),
                    OffsetDateTime.of(2026, 12, 8, 13, minute, 0, 0, ZoneOffset.UTC));
        }

        assertOrder("sort=sequence,asc", "ORDER BY r.seq ASC, r.seq ASC");
        assertOrder("sort=sequence,desc", "ORDER BY r.seq DESC, r.seq DESC");
        assertOrder("sort=occurredAt,asc", "ORDER BY r.occurred_at ASC, r.seq ASC");
        assertOrder("sort=resultId,desc", "ORDER BY r.result_id DESC, r.seq DESC");
        assertOrder("", "ORDER BY r.seq DESC, r.seq DESC");
    }

    @Test
    void paginationIsZeroBased() {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Пагинация результатов", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 8, 14, 0, 0, 0, ZoneOffset.UTC));
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 14, 1, 0, 0, ZoneOffset.UTC), null);
        for (int minute = 2; minute <= 4; minute++) {
            insertResult(UUID.randomUUID(), taskId, operationPk, "SUCCESS", "PENDING",
                    OffsetDateTime.of(2026, 12, 8, 14, minute, 0, 0, ZoneOffset.UTC),
                    OffsetDateTime.of(2026, 12, 8, 14, minute, 0, 0, ZoneOffset.UTC));
        }

        JsonNode first = getOk("/management/api/results?businessTaskId=" + businessTaskId + "&size=2&page=0");
        assertThat(first.get("size").asInt()).isEqualTo(2);
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("totalElements").asLong()).isEqualTo(3);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("content")).hasSize(2);
        JsonNode second = getOk("/management/api/results?businessTaskId=" + businessTaskId + "&size=2&page=1");
        assertThat(second.get("page").asInt()).isEqualTo(1);
        assertThat(second.get("content")).hasSize(1);
    }

    @Test
    void anonymousAccessRejectedAndReadsDoNotChangeJournals() {
        long resultsBefore = tableCount("result");
        long attemptsBefore = tableCount("delivery_attempt");
        long commandsBefore = tableCount("delivery_command");
        long tasksBefore = tableCount("external_task");
        long operationsBefore = tableCount("incoming_operation");
        long auditBefore = tableCount("external_audit");

        ResponseEntity<String> anonymous = get("/management/api/results", null);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(anonymous.getBody()).contains("\"status\":401");

        String path = "/management/api/results?size=100&sort=sequence,asc";
        String first = getOk(path).toString();
        getOk(path);
        getOk("/management/api/results?deliveryStatus=DELIVERED&page=0&size=5");

        assertThat(getOk(path).toString()).isEqualTo(first);
        assertThat(tableCount("result")).isEqualTo(resultsBefore);
        assertThat(tableCount("delivery_attempt")).isEqualTo(attemptsBefore);
        assertThat(tableCount("delivery_command")).isEqualTo(commandsBefore);
        assertThat(tableCount("external_task")).isEqualTo(tasksBefore);
        assertThat(tableCount("incoming_operation")).isEqualTo(operationsBefore);
        assertThat(tableCount("external_audit")).isEqualTo(auditBefore);
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/management/api/results?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = getOk(url).get("content").findValuesAsText("resultId");
        List<String> expected = jdbcTemplate.queryForList("""
                SELECT r.result_id
                FROM result r JOIN external_task t ON t.id = r.task_id
                """ + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }

    private long ownerAccountId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM owner_account WHERE login = '" + OWNER_LOGIN + "'", Long.class);
    }

    private long insertCommand(String kind, String orderedIdsJson, Long ownerAccountId, String preset) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO delivery_command (kind, ordered_result_ids, created_at,
                                                      created_by_owner_account_id, preset_at_command)
                        VALUES (?, ?::jsonb, now(), ?, ?)
                        RETURNING id
                        """,
                Long.class, kind, orderedIdsJson, ownerAccountId, preset);
    }

    private void insertAttempt(long commandId, int position, long resultSeq, String status,
                               OffsetDateTime startedAt, OffsetDateTime finishedAt,
                               Integer httpStatus, String errorMessage) {
        jdbcTemplate.update("""
                        INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq,
                                                      status, started_at, finished_at, http_status, error_message)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                commandId, position, resultSeq, status, startedAt, finishedAt, httpStatus, errorMessage);
    }

    private long insertCorrectedResult(UUID resultId, long taskId, String outcome, String deliveryStatus,
                                       OffsetDateTime occurredAt, OffsetDateTime createdAt) {
        String payload = "SUCCESS".equals(outcome) ? "{\"corrected\":true}" : null;
        String errorMessage = "FAILURE".equals(outcome) ? "Исправленная ошибка" : null;
        OffsetDateTime scheduledAt = "SCHEDULED_DELAY".equals(deliveryStatus) ? createdAt.plusSeconds(10) : null;
        return jdbcTemplate.queryForObject("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            created_by_owner_account_id, delivery_mode, delivery_status,
                                            scheduled_delivery_at)
                        VALUES (?, ?, NULL, 'CORRECTED', ?, ?::jsonb, ?, ?, ?, 'NORMAL', ?, 'AUTOMATIC', ?, ?)
                        RETURNING seq
                        """,
                Long.class, resultId, taskId, outcome, payload, errorMessage, occurredAt, createdAt,
                ownerAccountId(), deliveryStatus, scheduledAt);
    }

    private static JsonNode findByResultId(JsonNode page, UUID resultId) {
        for (JsonNode row : page.get("content")) {
            if (row.get("resultId").asText().equals(resultId.toString())) {
                return row;
            }
        }
        throw new AssertionError("Результат " + resultId + " не найден в странице: " + page);
    }
}
