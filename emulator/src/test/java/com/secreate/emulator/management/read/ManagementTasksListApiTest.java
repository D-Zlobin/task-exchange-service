package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /management/api/tasks: поиск по businessTaskId, фильтр по состоянию,
 * контрактные сортировки и zero-based пагинация (default 20, max 100),
 * счётчики операций и исполнений в строках, стабильность повторных чтений.
 */
class ManagementTasksListApiTest extends ManagementReadTestSupport {

    @Test
    void rowsExposeBusinessFieldsAndIndependentCounts() throws Exception {
        OffsetDateTime createdAt = OffsetDateTime.of(2026, 12, 2, 9, 30, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Сверка счётчиков", "EXECUTION_SUCCEEDED", createdAt);
        long firstOperation = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                createdAt.plusMinutes(1), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", createdAt.plusMinutes(2), null);
        insertExecution(taskId, firstOperation, createdAt.plusMinutes(1), createdAt.plusMinutes(1), "SUCCESS");

        JsonNode page = getOk("/management/api/tasks?query=" + businessTaskId);

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = page.get("content").get(0);
        assertThat(row.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(row.get("title").asText()).isEqualTo("Сверка счётчиков");
        assertThat(row.get("status").asText()).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(OffsetDateTime.parse(row.get("createdAt").asText())).isEqualTo(createdAt);
        assertThat(row.get("operationsTotal").asLong()).isEqualTo(2);
        assertThat(row.get("executionsTotal").asInt()).isEqualTo(1);
    }

    @Test
    void searchMatchesSubstringOfBusinessTaskIdAndStatusFilterWorks() {
        UUID target = UUID.randomUUID();
        insertTask(target, "Цель поиска", "REJECTED_CONTENT",
                OffsetDateTime.of(2026, 12, 3, 8, 0, 0, 0, ZoneOffset.UTC));
        String substring = target.toString().substring(0, 8);

        JsonNode found = getOk("/management/api/tasks?query=" + substring);

        long expectedTotal = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_task WHERE business_task_id::text LIKE '%' || ? || '%'",
                Long.class, substring);
        assertThat(found.get("totalElements").asLong()).isEqualTo(expectedTotal);
        assertThat(found.get("content").findValuesAsText("businessTaskId")).contains(target.toString());
        for (JsonNode row : found.get("content")) {
            assertThat(row.get("businessTaskId").asText()).contains(substring);
        }

        JsonNode filtered = getOk("/management/api/tasks?query=" + substring + "&status=REJECTED_CONTENT");
        assertThat(filtered.get("totalElements").asLong()).isEqualTo(1);
        assertThat(filtered.get("content").get(0).get("businessTaskId").asText())
                .isEqualTo(target.toString());

        JsonNode otherStatus = getOk("/management/api/tasks?query=" + substring + "&status=ACCEPTED");
        assertThat(otherStatus.get("totalElements").asLong()).isZero();
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        seedSortableTasks();

        assertOrder("sort=createdAt,asc", "ORDER BY created_at ASC, id ASC");
        assertOrder("sort=createdAt,desc", "ORDER BY created_at DESC, id DESC");
        assertOrder("sort=businessTaskId,asc", "ORDER BY business_task_id ASC, id ASC");
        assertOrder("sort=status,desc", "ORDER BY status DESC, id DESC");
        assertOrder("", "ORDER BY created_at DESC, id DESC");
        assertOrder("sort=businessTaskId", "ORDER BY business_task_id DESC, id DESC");
    }

    @Test
    void paginationIsZeroBasedAndCoversAllElements() {
        seedSortableTasks();
        int size = 2;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM external_task", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/management/api/tasks?size=" + size + "&page=0&sort=createdAt,asc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);
        assertThat(first.get("content")).hasSizeLessThanOrEqualTo(size);

        Set<String> seen = new HashSet<>();
        List<String> ordered = new ArrayList<>();
        for (int page = 0; page < totalPages; page++) {
            for (JsonNode row : getOk("/management/api/tasks?size=" + size + "&page=" + page
                    + "&sort=createdAt,asc").get("content")) {
                String businessTaskId = row.get("businessTaskId").asText();
                assertThat(seen.add(businessTaskId))
                        .as("элемент %s не должен повторяться на разных страницах", businessTaskId).isTrue();
                ordered.add(businessTaskId);
            }
        }
        List<String> expected = jdbcTemplate.queryForList(
                "SELECT business_task_id FROM external_task ORDER BY created_at ASC, id ASC",
                String.class);
        assertThat(ordered).isEqualTo(expected);

        JsonNode beyond = getOk("/management/api/tasks?size=" + size + "&page=" + totalPages);
        assertThat(beyond.get("content")).isEmpty();
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "page=abc",
                "sort=createdAt,sideways",
                "sort=unknownField,desc",
                "sort=createdAt,desc,extra",
                "status=NOT_A_STATUS");

        for (String query : queries) {
            ResponseEntity<String> response = get("/management/api/tasks?" + query, ownerCookie());
            assertThat(response.getStatusCode()).as("GET /management/api/tasks?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /management/api/tasks?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/management/api/tasks\"")
                    .contains("\"fieldErrors\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void repeatedReadsReturnIdenticalPageAndDoNotChangeJournals() throws Exception {
        seedSortableTasks();
        String url = "/management/api/tasks?sort=businessTaskId,asc&size=5";

        String first = getOk(url).toString();
        long tasks = tableCount("external_task");
        long operations = tableCount("incoming_operation");
        long executions = tableCount("execution");

        assertThat(getOk(url).toString()).isEqualTo(first);
        assertThat(tableCount("external_task")).isEqualTo(tasks);
        assertThat(tableCount("incoming_operation")).isEqualTo(operations);
        assertThat(tableCount("execution")).isEqualTo(executions);
    }

    private void seedSortableTasks() {
        insertTask(UUID.randomUUID(), "Сорт-A", "NOT_ACCEPTED",
                OffsetDateTime.of(2026, 12, 4, 8, 0, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Сорт-B", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 4, 9, 0, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Сорт-C", "EXECUTION_FAILED",
                OffsetDateTime.of(2026, 12, 4, 7, 0, 0, 0, ZoneOffset.UTC));
    }

    private void assertOrder(String query, String databaseOrder) {
        String suffix = query.isEmpty() ? "" : "?" + query;
        List<String> actual = new ArrayList<>();
        for (JsonNode row : getOk("/management/api/tasks" + suffix + (query.isEmpty() ? "?" : "&")
                + "size=100").get("content")) {
            actual.add(row.get("businessTaskId").asText());
        }
        List<String> expected = jdbcTemplate.queryForList(
                "SELECT business_task_id FROM external_task " + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }
}
