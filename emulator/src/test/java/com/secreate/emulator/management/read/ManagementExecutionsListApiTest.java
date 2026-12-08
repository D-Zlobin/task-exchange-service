package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /management/api/executions: независимый журнал фактических исполнений
 * (не более одной записи на businessTaskId); фильтры по businessTaskId и
 * исходу, сортировка по occurredAt, пагинация и стабильность повторных чтений.
 */
class ManagementExecutionsListApiTest extends ManagementReadTestSupport {

    @Test
    void singleExecutionIsExposedWithOutcomeTime() throws Exception {
        OffsetDateTime completedAt = OffsetDateTime.of(2026, 12, 7, 9, 15, 45, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Одно исполнение", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 7, 9, 0, 0, 0, ZoneOffset.UTC));
        long operationId = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 7, 9, 10, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 7, 9, 11, 0, 0, ZoneOffset.UTC), null);
        long executionId = insertExecution(taskId, operationId,
                OffsetDateTime.of(2026, 12, 7, 9, 14, 0, 0, ZoneOffset.UTC), completedAt, "SUCCESS");

        JsonNode page = getOk("/management/api/executions?businessTaskId=" + businessTaskId);

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = page.get("content").get(0);
        assertThat(row.get("executionId").asLong()).isEqualTo(executionId);
        assertThat(row.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(row.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(OffsetDateTime.parse(row.get("occurredAt").asText()))
                .as("occurredAt — время наступления исхода (completed_at)")
                .isEqualTo(completedAt);
    }

    @Test
    void filtersByOutcomeAndCountsMatchJournal() {
        UUID failedTask = UUID.randomUUID();
        long taskId = insertTask(failedTask, "Исполнение с ошибкой", "EXECUTION_FAILED",
                OffsetDateTime.of(2026, 12, 7, 10, 0, 0, 0, ZoneOffset.UTC));
        long operationId = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 7, 10, 1, 0, 0, ZoneOffset.UTC), null);
        insertExecution(taskId, operationId, OffsetDateTime.of(2026, 12, 7, 10, 1, 1, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 7, 10, 1, 2, 0, ZoneOffset.UTC), "FAILURE");

        JsonNode failures = getOk("/management/api/executions?outcome=FAILURE&size=100");
        long expectedFailures = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution WHERE outcome = 'FAILURE'", Long.class);
        assertThat(failures.get("totalElements").asLong()).isEqualTo(expectedFailures);
        for (JsonNode row : failures.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("FAILURE");
        }

        JsonNode byTask = getOk("/management/api/executions?businessTaskId=" + failedTask
                + "&outcome=SUCCESS");
        assertThat(byTask.get("totalElements").asLong()).isZero();
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "businessTaskId=not-a-uuid",
                "outcome=UNKNOWN",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=occurredAt,sideways",
                "sort=startedAt,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/management/api/executions?" + query, ownerCookie());
            assertThat(response.getStatusCode()).as("GET /management/api/executions?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /management/api/executions?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        seedExecutions();

        assertOrder("sort=occurredAt,asc", "ORDER BY e.completed_at ASC, e.id ASC");
        assertOrder("sort=occurredAt,desc", "ORDER BY e.completed_at DESC, e.id DESC");
        assertOrder("sort=executionId,asc", "ORDER BY e.id ASC, e.id ASC");
        assertOrder("", "ORDER BY e.completed_at DESC, e.id DESC");
    }

    @Test
    void paginationIsZeroBasedAndRepeatedReadsAreStable() throws Exception {
        seedExecutions();
        int size = 1;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM execution", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/management/api/executions?size=" + size + "&page=0&sort=occurredAt,desc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);
        assertThat(first.get("content")).hasSize(1);

        String snapshot = getOk("/management/api/executions?size=100&sort=occurredAt,asc").toString();
        getOk("/management/api/executions?size=100&sort=occurredAt,asc");
        assertThat(getOk("/management/api/executions?size=100&sort=occurredAt,asc").toString())
                .isEqualTo(snapshot);
    }

    private void seedExecutions() {
        for (int index = 0; index < 3; index++) {
            UUID businessTaskId = UUID.randomUUID();
            long taskId = insertTask(businessTaskId, "Исполнение " + index, "EXECUTION_SUCCEEDED",
                    OffsetDateTime.of(2026, 12, 7, 11, index, 0, 0, ZoneOffset.UTC));
            long operationId = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                    OffsetDateTime.of(2026, 12, 7, 11, index, 1, 0, ZoneOffset.UTC), null);
            insertExecution(taskId, operationId,
                    OffsetDateTime.of(2026, 12, 7, 11, index, 2, 0, ZoneOffset.UTC),
                    OffsetDateTime.of(2026, 12, 7, 11, index, 3, 0, ZoneOffset.UTC), "SUCCESS");
        }
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/management/api/executions?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = new java.util.ArrayList<>();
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
