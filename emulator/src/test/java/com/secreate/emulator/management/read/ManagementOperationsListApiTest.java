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
 * GET /management/api/operations: журнал входящих операций с отдельной записью
 * на каждую доставку; фильтры по businessTaskId и исходу, причина отказа
 * только для PERMANENT_REJECTION, пагинация и контрактные сортировки.
 */
class ManagementOperationsListApiTest extends ManagementReadTestSupport {

    @Test
    void rowsExposeOutcomesCorrelationAndRejectionReasonOnlyForRejection() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID acceptedOperation = UUID.randomUUID();
        UUID rejectedOperation = UUID.randomUUID();
        UUID rejectionCorrelation = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Журнал операций", "REJECTED_CONTENT",
                OffsetDateTime.of(2026, 12, 6, 10, 0, 0, 0, ZoneOffset.UTC));
        insertOperation(acceptedOperation, taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 10, 1, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), taskId, "TEMPORARY_ERROR",
                OffsetDateTime.of(2026, 12, 6, 10, 2, 0, 0, ZoneOffset.UTC), UUID.randomUUID());
        insertOperation(rejectedOperation, taskId, "PERMANENT_REJECTION",
                OffsetDateTime.of(2026, 12, 6, 10, 3, 0, 0, ZoneOffset.UTC), rejectionCorrelation);

        JsonNode page = getOk("/management/api/operations?businessTaskId=" + businessTaskId + "&size=100");

        assertThat(page.get("totalElements").asLong()).isEqualTo(3);
        JsonNode accepted = findByOperationId(page, acceptedOperation);
        assertThat(accepted.get("outcome").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.get("rejectionReason").isNull()).isTrue();
        assertThat(accepted.get("correlationId").isNull()).isTrue();
        JsonNode rejected = findByOperationId(page, rejectedOperation);
        assertThat(rejected.get("outcome").asText()).isEqualTo("PERMANENT_REJECTION");
        assertThat(rejected.get("rejectionReason").asText()).isEqualTo("Некорректное содержимое задания");
        assertThat(rejected.get("correlationId").asText()).isEqualTo(rejectionCorrelation.toString());
        for (JsonNode row : page.get("content")) {
            if (!"PERMANENT_REJECTION".equals(row.get("outcome").asText())) {
                assertThat(row.get("rejectionReason").isNull())
                        .as("rejectionReason заполнен только для PERMANENT_REJECTION").isTrue();
            }
            assertThat(OffsetDateTime.parse(row.get("receivedAt").asText()))
                    .isAfterOrEqualTo(OffsetDateTime.of(2026, 12, 6, 10, 1, 0, 0, ZoneOffset.UTC));
        }
    }

    @Test
    void filtersByBusinessTaskIdAndOutcome() {
        UUID firstTask = UUID.randomUUID();
        UUID secondTask = UUID.randomUUID();
        long firstTaskId = insertTask(firstTask, "Операции-A", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 6, 11, 0, 0, 0, ZoneOffset.UTC));
        long secondTaskId = insertTask(secondTask, "Операции-B", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 6, 11, 1, 0, 0, ZoneOffset.UTC));
        insertOperation(UUID.randomUUID(), firstTaskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 11, 2, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), firstTaskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 11, 3, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), secondTaskId, "TEMPORARY_ERROR",
                OffsetDateTime.of(2026, 12, 6, 11, 4, 0, 0, ZoneOffset.UTC), null);

        JsonNode byTask = getOk("/management/api/operations?businessTaskId=" + firstTask + "&size=100");
        assertThat(byTask.get("totalElements").asLong()).isEqualTo(2);
        for (JsonNode row : byTask.get("content")) {
            assertThat(row.get("businessTaskId").asText()).isEqualTo(firstTask.toString());
        }

        JsonNode byOutcome = getOk("/management/api/operations?outcome=ACCEPTED&size=100");
        long expectedAccepted = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM incoming_operation WHERE outcome = 'ACCEPTED'", Long.class);
        assertThat(byOutcome.get("totalElements").asLong()).isEqualTo(expectedAccepted);
        for (JsonNode row : byOutcome.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("ACCEPTED");
        }

        JsonNode combined = getOk("/management/api/operations?businessTaskId=" + secondTask
                + "&outcome=TEMPORARY_ERROR");
        assertThat(combined.get("totalElements").asLong()).isEqualTo(1);
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "businessTaskId=not-a-uuid",
                "outcome=UNKNOWN_OUTCOME",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=receivedAt,sideways",
                "sort=sqlInjection,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/management/api/operations?" + query, ownerCookie());
            assertThat(response.getStatusCode()).as("GET /management/api/operations?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /management/api/operations?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Сортировка операций", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 12, 0, 0, 0, ZoneOffset.UTC));
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 12, 1, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 12, 2, 0, 0, ZoneOffset.UTC), null);

        assertOrder("sort=receivedAt,asc", "ORDER BY io.received_at ASC, io.id ASC");
        assertOrder("sort=receivedAt,desc", "ORDER BY io.received_at DESC, io.id DESC");
        assertOrder("sort=operationId,asc", "ORDER BY io.operation_id ASC, io.id ASC");
        assertOrder("", "ORDER BY io.received_at DESC, io.id DESC");
    }

    @Test
    void paginationIsZeroBasedAndRepeatedReadsAreStable() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Пагинация операций", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 6, 13, 0, 0, 0, ZoneOffset.UTC));
        for (int minute = 1; minute <= 3; minute++) {
            insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                    OffsetDateTime.of(2026, 12, 6, 13, minute, 0, 0, ZoneOffset.UTC), null);
        }

        JsonNode first = getOk("/management/api/operations?businessTaskId=" + businessTaskId + "&size=2&page=0");
        assertThat(first.get("size").asInt()).isEqualTo(2);
        assertThat(first.get("totalElements").asLong()).isEqualTo(3);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("content")).hasSize(2);
        JsonNode second = getOk("/management/api/operations?businessTaskId=" + businessTaskId + "&size=2&page=1");
        assertThat(second.get("page").asInt()).isEqualTo(1);
        assertThat(second.get("content")).hasSize(1);

        String snapshot = getOk("/management/api/operations?size=100&sort=receivedAt,asc").toString();
        getOk("/management/api/operations?size=100&sort=receivedAt,asc");
        assertThat(getOk("/management/api/operations?size=100&sort=receivedAt,asc").toString())
                .isEqualTo(snapshot);
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/management/api/operations?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = getOk(url).get("content").findValuesAsText("operationId");
        List<String> expected = jdbcTemplate.queryForList("""
                SELECT io.operation_id
                FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
                """ + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }

    private static JsonNode findByOperationId(JsonNode page, UUID operationId) {
        for (JsonNode row : page.get("content")) {
            if (row.get("operationId").asText().equals(operationId.toString())) {
                return row;
            }
        }
        throw new AssertionError("Операция " + operationId + " не найдена в странице: " + page);
    }
}
