package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /external-api/tasks и /external-api/tasks/{businessTaskId}: реестр
 * внешних заданий с поиском по businessTaskId, фильтром состояния,
 * контрактными сортировками и zero-based пагинацией; карточка с фактом
 * бизнес-исполнения. Строки совпадают с реестром консоли владельца (общая
 * проекция ManagementReadService); невалидные параметры — 400, неизвестное
 * задание — 404.
 */
class ExternalTasksApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void rowsExposeBusinessFieldsAndIndependentCounts() {
        OffsetDateTime createdAt = OffsetDateTime.of(2026, 12, 8, 11, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Внешний реестр", "EXECUTION_SUCCEEDED", createdAt);
        long firstOperation = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                createdAt.plusMinutes(1), null);
        insertOperation(UUID.randomUUID(), taskId, "TEMPORARY_ERROR", createdAt.plusMinutes(2), null);
        insertExecution(taskId, firstOperation, createdAt.plusMinutes(1), createdAt.plusMinutes(2), "SUCCESS");

        JsonNode page = getOk("/external-api/tasks?query=" + businessTaskId);

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = page.get("content").get(0);
        assertThat(row.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(row.get("title").asText()).isEqualTo("Внешний реестр");
        assertThat(row.get("status").asText()).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(OffsetDateTime.parse(row.get("createdAt").asText())).isEqualTo(createdAt);
        assertThat(row.get("operationsTotal").asLong()).isEqualTo(2);
        assertThat(row.get("executionsTotal").asInt()).isEqualTo(1);
        assertThat(row.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("businessTaskId", "title", "createdAt", "status",
                        "operationsTotal", "executionsTotal");
    }

    @Test
    void searchMatchesSubstringAndStatusFilterWorks() {
        UUID target = UUID.randomUUID();
        insertTask(target, "Цель внешнего поиска", "REJECTED_CONTENT",
                OffsetDateTime.of(2026, 12, 8, 12, 0, 0, 0, ZoneOffset.UTC));
        String substring = target.toString().substring(0, 8);

        JsonNode found = getOk("/external-api/tasks?query=" + substring);
        long expectedTotal = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_task WHERE business_task_id::text LIKE '%' || ? || '%'",
                Long.class, substring);
        assertThat(found.get("totalElements").asLong()).isEqualTo(expectedTotal);
        for (JsonNode row : found.get("content")) {
            assertThat(row.get("businessTaskId").asText()).contains(substring);
        }

        JsonNode filtered = getOk("/external-api/tasks?query=" + substring + "&status=REJECTED_CONTENT");
        assertThat(filtered.get("totalElements").asLong()).isEqualTo(1);
        assertThat(filtered.get("content").get(0).get("businessTaskId").asText())
                .isEqualTo(target.toString());

        JsonNode otherStatus = getOk("/external-api/tasks?query=" + substring + "&status=ACCEPTED");
        assertThat(otherStatus.get("totalElements").asLong()).isZero();
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        insertTask(UUID.randomUUID(), "Внешняя сортировка-A", "NOT_ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 13, 0, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Внешняя сортировка-B", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 13, 1, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Внешняя сортировка-C", "EXECUTION_FAILED",
                OffsetDateTime.of(2026, 12, 8, 12, 59, 0, 0, ZoneOffset.UTC));

        assertOrder("sort=createdAt,asc", "ORDER BY created_at ASC, id ASC");
        assertOrder("sort=createdAt,desc", "ORDER BY created_at DESC, id DESC");
        assertOrder("sort=businessTaskId,asc", "ORDER BY business_task_id ASC, id ASC");
        assertOrder("sort=status,desc", "ORDER BY status DESC, id DESC");
        assertOrder("", "ORDER BY created_at DESC, id DESC");
        assertOrder("sort=businessTaskId", "ORDER BY business_task_id DESC, id DESC");
    }

    @Test
    void paginationIsZeroBasedAndCoversAllElements() {
        insertTask(UUID.randomUUID(), "Внешняя пагинация-A", "NOT_ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 13, 10, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Внешняя пагинация-B", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 13, 11, 0, 0, ZoneOffset.UTC));
        insertTask(UUID.randomUUID(), "Внешняя пагинация-C", "EXECUTION_FAILED",
                OffsetDateTime.of(2026, 12, 8, 13, 9, 0, 0, ZoneOffset.UTC));
        int size = 2;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM external_task", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/external-api/tasks?size=" + size + "&page=0&sort=createdAt,asc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);
        assertThat(first.get("content")).hasSizeLessThanOrEqualTo(size);

        Set<String> seen = new HashSet<>();
        List<String> ordered = new ArrayList<>();
        for (int page = 0; page < totalPages; page++) {
            for (JsonNode row : getOk("/external-api/tasks?size=" + size + "&page=" + page
                    + "&sort=createdAt,asc").get("content")) {
                String businessTaskId = row.get("businessTaskId").asText();
                assertThat(seen.add(businessTaskId))
                        .as("элемент %s не должен повторяться на разных страницах", businessTaskId).isTrue();
                ordered.add(businessTaskId);
            }
        }
        List<String> expected = jdbcTemplate.queryForList(
                "SELECT business_task_id FROM external_task ORDER BY created_at ASC, id ASC", String.class);
        assertThat(ordered).isEqualTo(expected);

        JsonNode beyond = getOk("/external-api/tasks?size=" + size + "&page=" + totalPages);
        assertThat(beyond.get("content")).isEmpty();
    }

    @Test
    void invalidListParametersAreRejectedWithErrorResponse() {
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
            ResponseEntity<String> response = get("/external-api/tasks?" + query, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET /external-api/tasks?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /external-api/tasks?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/external-api/tasks\"")
                    .contains("\"fieldErrors\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void taskDetailExposesExecutionFact() {
        OffsetDateTime createdAt = OffsetDateTime.of(2026, 12, 8, 14, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Карточка с исполнением", "EXECUTION_FAILED", createdAt);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                createdAt.plusMinutes(1), null);
        long executionId = insertExecution(taskId, operationPk, createdAt.plusMinutes(1),
                createdAt.plusMinutes(2), "FAILURE");

        JsonNode detail = getOk("/external-api/tasks/" + businessTaskId);

        assertThat(detail.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(detail.get("title").asText()).isEqualTo("Карточка с исполнением");
        assertThat(detail.get("description").asText()).isEqualTo("Описание задания «Карточка с исполнением»");
        assertThat(detail.get("status").asText()).isEqualTo("EXECUTION_FAILED");
        assertThat(detail.get("operationsTotal").asLong()).isEqualTo(1);
        assertThat(detail.get("executionsTotal").asInt()).isEqualTo(1);
        JsonNode execution = detail.get("execution");
        assertThat(execution.get("executionId").asLong()).isEqualTo(executionId);
        assertThat(execution.get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(OffsetDateTime.parse(execution.get("occurredAt").asText()))
                .isEqualTo(createdAt.plusMinutes(2));
        assertThat(detail.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("businessTaskId", "title", "description", "createdAt", "status",
                        "operationsTotal", "executionsTotal", "execution");
    }

    @Test
    void taskDetailWithoutExecutionHasNullFact() {
        UUID businessTaskId = UUID.randomUUID();
        insertTask(businessTaskId, "Карточка без исполнения", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 8, 15, 0, 0, 0, ZoneOffset.UTC));

        JsonNode detail = getOk("/external-api/tasks/" + businessTaskId);

        assertThat(detail.get("executionsTotal").asInt()).isZero();
        assertThat(detail.get("execution").isNull()).isTrue();
    }

    @Test
    void unknownTaskIsNotFound() {
        UUID unknown = UUID.randomUUID();
        ResponseEntity<String> response = get("/external-api/tasks/" + unknown, SERVICE_TOKEN);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        JsonNode error = readJson(response);
        assertThat(error.get("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(error.get("status").asInt()).isEqualTo(404);
        assertThat(error.get("path").asText()).isEqualTo("/external-api/tasks/" + unknown);
        assertNoStackTrace(response.getBody());
    }

    @Test
    void malformedTaskIdIsBadRequest() {
        ResponseEntity<String> response = get("/external-api/tasks/not-a-uuid", SERVICE_TOKEN);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(readJson(response).get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertNoStackTrace(response.getBody());
    }

    private void assertOrder(String query, String databaseOrder) {
        String suffix = query.isEmpty() ? "?" : "?" + query + "&";
        List<String> actual = new ArrayList<>();
        for (JsonNode row : getOk("/external-api/tasks" + suffix + "size=100").get("content")) {
            actual.add(row.get("businessTaskId").asText());
        }
        List<String> expected = jdbcTemplate.queryForList(
                "SELECT business_task_id FROM external_task " + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }
}
