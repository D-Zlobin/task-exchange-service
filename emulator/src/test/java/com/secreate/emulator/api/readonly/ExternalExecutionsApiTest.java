package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /external-api/executions: независимый журнал бизнес-исполнений — не
 * более одной записи на businessTaskId. Фильтры по заданию и исходу,
 * контрактные сортировки (occurredAt — время наступления исхода) и zero-based
 * пагинация. Невалидные параметры — 400.
 */
class ExternalExecutionsApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void rowsExposeExecutionFacts() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 20, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Исполнения-A", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                base.plusMinutes(1), null);
        long executionId = insertExecution(taskId, operationPk, base.plusMinutes(1),
                base.plusMinutes(2), "SUCCESS");

        JsonNode page = getOk("/external-api/executions?businessTaskId=" + businessTaskId);

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = page.get("content").get(0);
        assertThat(row.get("executionId").asLong()).isEqualTo(executionId);
        assertThat(row.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(row.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(OffsetDateTime.parse(row.get("occurredAt").asText())).isEqualTo(base.plusMinutes(2));
        assertThat(row.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("executionId", "businessTaskId", "outcome", "occurredAt");
    }

    @Test
    void atMostOneExecutionPerBusinessTaskId() {
        JsonNode page = getOk("/external-api/executions?size=100");
        List<String> taskIds = page.get("content").findValuesAsText("businessTaskId");
        assertThat(taskIds).doesNotHaveDuplicates();
        long expected = jdbcTemplate.queryForObject("SELECT count(*) FROM execution", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expected);
    }

    @Test
    void outcomeFilterMatchesDatabase() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 21, 0, 0, 0, ZoneOffset.UTC);
        UUID failedTask = UUID.randomUUID();
        long taskId = insertTask(failedTask, "Исполнения-отказ", "EXECUTION_FAILED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                base.plusMinutes(1), null);
        insertExecution(taskId, operationPk, base.plusMinutes(1), base.plusMinutes(2), "FAILURE");

        JsonNode page = getOk("/external-api/executions?outcome=FAILURE&size=100");
        long expected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution WHERE outcome = 'FAILURE'", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expected);
        assertThat(page.get("content").findValuesAsText("businessTaskId")).contains(failedTask.toString());
        for (JsonNode row : page.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("FAILURE");
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 22, 0, 0, 0, ZoneOffset.UTC);
        for (int index = 0; index < 2; index++) {
            UUID businessTaskId = UUID.randomUUID();
            long taskId = insertTask(businessTaskId, "Сортировка исполнений-" + index, "EXECUTION_SUCCEEDED",
                    base.plusMinutes(index));
            long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                    base.plusMinutes(index), null);
            insertExecution(taskId, operationPk, base.plusMinutes(index),
                    base.plusMinutes(index).plusSeconds(30), "SUCCESS");
        }

        assertOrder("sort=occurredAt,asc", "ORDER BY e.completed_at ASC, e.id ASC");
        assertOrder("sort=occurredAt,desc", "ORDER BY e.completed_at DESC, e.id DESC");
        assertOrder("sort=executionId,asc", "ORDER BY e.id ASC, e.id ASC");
        assertOrder("sort=businessTaskId,desc", "ORDER BY t.business_task_id DESC, e.id DESC");
        assertOrder("", "ORDER BY e.completed_at DESC, e.id DESC");
    }

    @Test
    void paginationIsZeroBased() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 22, 30, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Пагинация исполнений", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                base.plusMinutes(1), null);
        insertExecution(taskId, operationPk, base.plusMinutes(1), base.plusMinutes(2), "SUCCESS");
        int size = 2;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM execution", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/external-api/executions?size=" + size + "&page=0&sort=executionId,asc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);

        List<Long> ordered = new ArrayList<>();
        for (int page = 0; page < totalPages; page++) {
            for (JsonNode row : getOk("/external-api/executions?size=" + size + "&page=" + page
                    + "&sort=executionId,asc").get("content")) {
                ordered.add(row.get("executionId").asLong());
            }
        }
        List<Long> expected = jdbcTemplate.queryForList(
                "SELECT id FROM execution ORDER BY id ASC", Long.class);
        assertThat(ordered).isEqualTo(expected);
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "businessTaskId=not-a-uuid",
                "outcome=PARTIAL",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=occurredAt,sideways",
                "sort=unknownField,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/external-api/executions?" + query, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET /external-api/executions?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /external-api/executions?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/external-api/executions\"");
            assertNoStackTrace(response.getBody());
        }
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/external-api/executions?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = new ArrayList<>();
        for (JsonNode row : getOk(url).get("content")) {
            actual.add(row.get("executionId").asText());
        }
        List<String> expected = jdbcTemplate.queryForList("""
                SELECT e.id
                FROM execution e JOIN external_task t ON t.id = e.task_id
                """ + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }
}
