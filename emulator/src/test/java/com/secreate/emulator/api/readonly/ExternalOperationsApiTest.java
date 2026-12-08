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
 * GET /external-api/operations: внешний журнал входящих операций — отдельная
 * запись с operationId на каждую доставку, включая повторы одного
 * businessTaskId. Фильтры по заданию и исходу, контрактные сортировки и
 * zero-based пагинация; причина отказа заполнена только для
 * PERMANENT_REJECTION. Невалидные параметры — 400.
 */
class ExternalOperationsApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void everyDeliveryIsSeparateRowIncludingRepeats() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 16, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Операции повторов", "EXECUTION_SUCCEEDED", base);
        UUID firstOperationId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        insertOperation(firstOperationId, taskId, "TEMPORARY_ERROR", base.plusMinutes(1), correlationId);
        insertOperation(UUID.randomUUID(), taskId, "TEMPORARY_ERROR", base.plusMinutes(2), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(3), null);

        JsonNode page = getOk("/external-api/operations?businessTaskId=" + businessTaskId + "&size=100");

        assertThat(page.get("totalElements").asLong()).isEqualTo(3);
        List<String> outcomes = page.get("content").findValuesAsText("outcome");
        assertThat(outcomes).containsExactlyInAnyOrder("TEMPORARY_ERROR", "TEMPORARY_ERROR", "ACCEPTED");
        JsonNode first = null;
        for (JsonNode row : page.get("content")) {
            assertThat(row.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
            assertThat(row.properties()).extracting(Map.Entry::getKey)
                    .containsExactlyInAnyOrder("operationId", "businessTaskId", "receivedAt",
                            "correlationId", "outcome", "rejectionReason");
            if (row.get("operationId").asText().equals(firstOperationId.toString())) {
                first = row;
            }
        }
        assertThat(first).as("первая операция присутствует").isNotNull();
        assertThat(first.get("correlationId").asText()).isEqualTo(correlationId.toString());
        assertThat(first.get("rejectionReason").isNull()).isTrue();
        assertThat(OffsetDateTime.parse(first.get("receivedAt").asText())).isEqualTo(base.plusMinutes(1));
    }

    @Test
    void rejectionReasonIsExposedOnlyForPermanentRejection() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 17, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Операции отказа", "REJECTED_CONTENT", base);
        insertOperation(UUID.randomUUID(), taskId, "PERMANENT_REJECTION", base.plusMinutes(1), null);

        JsonNode page = getOk("/external-api/operations?businessTaskId=" + businessTaskId
                + "&outcome=PERMANENT_REJECTION");

        assertThat(page.get("totalElements").asLong()).isEqualTo(1);
        JsonNode row = page.get("content").get(0);
        assertThat(row.get("outcome").asText()).isEqualTo("PERMANENT_REJECTION");
        assertThat(row.get("rejectionReason").asText()).isEqualTo("Некорректное содержимое задания");
    }

    @Test
    void outcomeFilterMatchesDatabase() {
        JsonNode page = getOk("/external-api/operations?outcome=TEMPORARY_ERROR&size=100");
        long expected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM incoming_operation WHERE outcome = 'TEMPORARY_ERROR'", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expected);
        for (JsonNode row : page.get("content")) {
            assertThat(row.get("outcome").asText()).isEqualTo("TEMPORARY_ERROR");
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 18, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Сортировка операций", "ACCEPTED", base);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(2), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(1), null);

        assertOrder("sort=receivedAt,asc", "ORDER BY io.received_at ASC, io.id ASC");
        assertOrder("sort=receivedAt,desc", "ORDER BY io.received_at DESC, io.id DESC");
        assertOrder("sort=operationId,asc", "ORDER BY io.operation_id ASC, io.id ASC");
        assertOrder("sort=businessTaskId,desc", "ORDER BY t.business_task_id DESC, io.id DESC");
        assertOrder("", "ORDER BY io.received_at DESC, io.id DESC");
    }

    @Test
    void paginationIsZeroBased() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 19, 0, 0, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Пагинация операций", "ACCEPTED", base);
        for (int minute = 1; minute <= 3; minute++) {
            insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(minute), null);
        }

        JsonNode first = getOk("/external-api/operations?businessTaskId=" + businessTaskId + "&size=2&page=0");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(2);
        assertThat(first.get("totalElements").asLong()).isEqualTo(3);
        assertThat(first.get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("content")).hasSize(2);
        JsonNode second = getOk("/external-api/operations?businessTaskId=" + businessTaskId + "&size=2&page=1");
        assertThat(second.get("page").asInt()).isEqualTo(1);
        assertThat(second.get("content")).hasSize(1);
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
            ResponseEntity<String> response = get("/external-api/operations?" + query, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET /external-api/operations?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /external-api/operations?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/external-api/operations\"");
            assertNoStackTrace(response.getBody());
        }
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/external-api/operations?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<String> actual = new ArrayList<>();
        for (JsonNode row : getOk(url).get("content")) {
            actual.add(row.get("operationId").asText());
        }
        List<String> expected = jdbcTemplate.queryForList("""
                SELECT io.operation_id
                FROM incoming_operation io JOIN external_task t ON t.id = io.task_id
                """ + databaseOrder + " LIMIT 100", String.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }
}
