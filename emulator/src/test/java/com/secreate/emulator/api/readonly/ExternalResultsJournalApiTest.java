package com.secreate.emulator.api.readonly;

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
 * GET /external-api/results/journal: журнальное представление исходящих
 * результатов для основного backend — первичные и исправленные результаты,
 * дубли, задержки и реальные попытки доставки (число попыток, время последней
 * попытки и последней успешной доставки) с монотонным sequence. Схема строк
 * идентична реестру консоли владельца; фильтры по заданию/исходу/
 * происхождению/состоянию доставки, контрактные сортировки, zero-based
 * пагинация. Невалидные параметры — 400.
 */
class ExternalResultsJournalApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void rowsExposeRealDeliveryAttemptsAndDuplicates() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 9, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Журнал доставок", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(operationId, taskId, "ACCEPTED", base.plusMinutes(1), null);

        UUID deliveredResultId = UUID.randomUUID();
        long deliveredSeq = insertResult(deliveredResultId, taskId, operationPk, "SUCCESS", "DELIVERED",
                base.plusMinutes(2), base.plusMinutes(2));
        long commandId = insertCommand("AUTOMATIC", "[]", null, "NORMAL");
        insertAttempt(commandId, 0, deliveredSeq, "FAILURE",
                base.plusMinutes(3), base.plusMinutes(3).plusSeconds(1), 503,
                "Основной backend ответил статусом 503");
        insertAttempt(commandId, 1, deliveredSeq, "SUCCESS",
                base.plusMinutes(4), base.plusMinutes(4).plusSeconds(1), 202, null);
        // Намеренный дубль доставки того же результата — новая команда, новая попытка.
        long duplicateCommandId = insertCommand("MANUAL", "[\"" + deliveredResultId + "\"]",
                ownerAccountId(), "NORMAL");
        insertAttempt(duplicateCommandId, 0, deliveredSeq, "SUCCESS",
                base.plusMinutes(5), base.plusMinutes(5).plusSeconds(1), 202, null);

        UUID pendingResultId = UUID.randomUUID();
        insertResult(pendingResultId, taskId, operationPk, "FAILURE", "PENDING",
                base.plusMinutes(6), base.plusMinutes(6));

        UUID correctedResultId = UUID.randomUUID();
        insertCorrectedResult(correctedResultId, taskId, "SUCCESS", "HELD",
                base.plusMinutes(7), base.plusMinutes(7));

        JsonNode page = getOk("/external-api/results/journal?businessTaskId=" + businessTaskId + "&size=100");
        assertThat(page.get("totalElements").asLong()).isEqualTo(3);

        JsonNode delivered = findByResultId(page, deliveredResultId);
        assertThat(delivered.get("sequence").asLong()).isEqualTo(deliveredSeq);
        assertThat(delivered.get("operationId").asText()).isEqualTo(operationId.toString());
        assertThat(delivered.get("source").asText()).isEqualTo("EXECUTION");
        JsonNode delivery = delivered.get("delivery");
        assertThat(delivery.get("status").asText()).isEqualTo("DELIVERED");
        assertThat(delivery.get("attempts").asLong()).isEqualTo(3);
        assertThat(OffsetDateTime.parse(delivery.get("lastAttemptAt").asText()).toInstant())
                .isEqualTo(base.plusMinutes(5).toInstant());
        assertThat(OffsetDateTime.parse(delivery.get("deliveredAt").asText()).toInstant())
                .isEqualTo(base.plusMinutes(5).plusSeconds(1).toInstant());

        JsonNode pending = findByResultId(page, pendingResultId);
        assertThat(pending.get("delivery").get("status").asText()).isEqualTo("PENDING");
        assertThat(pending.get("delivery").get("attempts").asLong()).isZero();
        assertThat(pending.get("delivery").get("lastAttemptAt").isNull()).isTrue();
        assertThat(pending.get("delivery").get("deliveredAt").isNull()).isTrue();

        JsonNode corrected = findByResultId(page, correctedResultId);
        assertThat(corrected.get("operationId").isNull())
                .as("operationId равен null для исправленного результата").isTrue();
        assertThat(corrected.get("source").asText()).isEqualTo("CORRECTED");
        assertThat(corrected.get("delivery").get("status").asText()).isEqualTo("HELD");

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
    void journalMatchesDatabaseRowsAndSequences() {
        JsonNode page = getOk("/external-api/results/journal?size=100&sort=sequence,asc");
        List<String> actual = page.get("content").findValuesAsText("resultId");
        List<String> expected = jdbcTemplate.queryForList(
                "SELECT result_id FROM result ORDER BY seq ASC LIMIT 100", String.class);
        assertThat(actual).isEqualTo(expected);
        List<Long> sequences = new java.util.ArrayList<>();
        page.get("content").findValues("sequence").forEach(node -> sequences.add(node.asLong()));
        List<Long> expectedSequences = jdbcTemplate.queryForList(
                "SELECT seq FROM result ORDER BY seq ASC LIMIT 100", Long.class);
        assertThat(sequences).isEqualTo(expectedSequences);
    }

    @Test
    void filtersByOutcomeSourceAndDeliveryStatus() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 10, 0, 0, 0, ZoneOffset.UTC);
        UUID firstTask = UUID.randomUUID();
        long firstTaskId = insertTask(firstTask, "Фильтры журнала-A", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), firstTaskId, "ACCEPTED",
                base.plusMinutes(1), null);
        insertResult(UUID.randomUUID(), firstTaskId, operationPk, "SUCCESS", "DELIVERED",
                base.plusMinutes(2), base.plusMinutes(2));
        insertResult(UUID.randomUUID(), firstTaskId, operationPk, "FAILURE", "PENDING",
                base.plusMinutes(3), base.plusMinutes(3));

        JsonNode byTask = getOk("/external-api/results/journal?businessTaskId=" + firstTask + "&size=100");
        assertThat(byTask.get("totalElements").asLong()).isEqualTo(2);
        for (JsonNode row : byTask.get("content")) {
            assertThat(row.get("businessTaskId").asText()).isEqualTo(firstTask.toString());
        }

        JsonNode byOutcome = getOk("/external-api/results/journal?outcome=FAILURE&size=100");
        long expectedFailures = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM result WHERE outcome = 'FAILURE'", Long.class);
        assertThat(byOutcome.get("totalElements").asLong()).isEqualTo(expectedFailures);
        for (JsonNode row : byOutcome.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("FAILURE");
        }

        JsonNode bySource = getOk("/external-api/results/journal?source=CORRECTED&size=100");
        long expectedCorrected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM result WHERE source = 'CORRECTED'", Long.class);
        assertThat(bySource.get("totalElements").asLong()).isEqualTo(expectedCorrected);
        for (JsonNode row : bySource.get("content")) {
            assertThat(row.get("source").asText()).isEqualTo("CORRECTED");
        }

        JsonNode byDeliveryStatus = getOk("/external-api/results/journal?deliveryStatus=PENDING&size=100");
        assertThat(byDeliveryStatus.get("totalElements").asLong())
                .isEqualTo(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM result WHERE delivery_status = 'PENDING'", Long.class));
        for (JsonNode row : byDeliveryStatus.get("content")) {
            assertThat(row.get("delivery").get("status").asText()).isEqualTo("PENDING");
        }

        JsonNode combined = getOk("/external-api/results/journal?businessTaskId=" + firstTask
                + "&outcome=SUCCESS&source=EXECUTION&deliveryStatus=DELIVERED");
        assertThat(combined.get("totalElements").asLong()).isEqualTo(1);
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        assertOrder("sort=sequence,asc", "ORDER BY r.seq ASC, r.seq ASC");
        assertOrder("sort=sequence,desc", "ORDER BY r.seq DESC, r.seq DESC");
        assertOrder("sort=occurredAt,asc", "ORDER BY r.occurred_at ASC, r.seq ASC");
        assertOrder("sort=resultId,desc", "ORDER BY r.result_id DESC, r.seq DESC");
        assertOrder("", "ORDER BY r.seq DESC, r.seq DESC");
    }

    @Test
    void paginationIsZeroBased() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 11, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Пагинация журнала", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                base.plusMinutes(1), null);
        for (int minute = 2; minute <= 4; minute++) {
            insertResult(UUID.randomUUID(), taskId, operationPk, "SUCCESS", "PENDING",
                    base.plusMinutes(minute), base.plusMinutes(minute));
        }

        JsonNode first = getOk("/external-api/results/journal?businessTaskId=" + businessTaskId
                + "&size=2&page=0");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(2);
        assertThat(first.get("totalElements").asLong()).isEqualTo(3);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("content")).hasSize(2);
        JsonNode second = getOk("/external-api/results/journal?businessTaskId=" + businessTaskId
                + "&size=2&page=1");
        assertThat(second.get("content")).hasSize(1);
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
            ResponseEntity<String> response = get("/external-api/results/journal?" + query, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET /external-api/results/journal?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /external-api/results/journal?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/external-api/results/journal\"");
            assertNoStackTrace(response.getBody());
        }
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/external-api/results/journal?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = getOk(url).get("content").findValuesAsText("resultId");
        List<String> expected = jdbcTemplate.queryForList("""
                SELECT r.result_id
                FROM result r JOIN external_task t ON t.id = r.task_id
                """ + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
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
