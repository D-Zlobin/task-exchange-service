package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /management/api/tasks/{businessTaskId}: полное внешнее представление
 * задания с бизнес-полями, состоянием приёма и фактическим исполнением;
 * 404 для отсутствующего UUID, 400 для невалидного идентификатора.
 */
class ManagementTaskDetailApiTest extends ManagementReadTestSupport {

    @Test
    void detailExposesExecutionFactWithOutcomeTime() throws Exception {
        OffsetDateTime createdAt = OffsetDateTime.of(2026, 12, 5, 12, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime completedAt = OffsetDateTime.of(2026, 12, 5, 12, 2, 30, 0, ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Карточка с исполнением", "EXECUTION_SUCCEEDED", createdAt);
        long firstOperation = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                createdAt.plusMinutes(1), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", createdAt.plusMinutes(2), UUID.randomUUID());
        long executionId = insertExecution(taskId, firstOperation, createdAt.plusMinutes(1),
                completedAt, "SUCCESS");

        JsonNode detail = getOk("/management/api/tasks/" + businessTaskId);

        assertThat(detail.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(detail.get("title").asText()).isEqualTo("Карточка с исполнением");
        assertThat(detail.get("description").asText()).contains("Карточка с исполнением");
        assertThat(OffsetDateTime.parse(detail.get("createdAt").asText())).isEqualTo(createdAt);
        assertThat(detail.get("status").asText()).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(detail.get("operationsTotal").asLong()).isEqualTo(2);
        assertThat(detail.get("executionsTotal").asInt()).isEqualTo(1);
        assertThat(detail.get("execution").isNull()).isFalse();
        assertThat(detail.get("execution").get("executionId").asLong()).isEqualTo(executionId);
        assertThat(detail.get("execution").get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(OffsetDateTime.parse(detail.get("execution").get("occurredAt").asText()))
                .as("occurredAt исполнения — время наступления исхода (completed_at)")
                .isEqualTo(completedAt);
    }

    @Test
    void detailWithoutExecutionHasNullFactAndZeroCounters() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Без исполнения", "NOT_ACCEPTED",
                OffsetDateTime.of(2026, 12, 5, 13, 0, 0, 0, ZoneOffset.UTC));
        insertOperation(UUID.randomUUID(), taskId, "TEMPORARY_ERROR",
                OffsetDateTime.of(2026, 12, 5, 13, 1, 0, 0, ZoneOffset.UTC), null);

        JsonNode detail = getOk("/management/api/tasks/" + businessTaskId);

        assertThat(detail.get("status").asText()).isEqualTo("NOT_ACCEPTED");
        assertThat(detail.get("operationsTotal").asLong()).isEqualTo(1);
        assertThat(detail.get("executionsTotal").asInt()).isZero();
        assertThat(detail.get("execution").isNull()).isTrue();
    }

    @Test
    void unknownBusinessTaskIdIsNotFound() {
        UUID missing = UUID.randomUUID();

        ResponseEntity<String> response = get("/management/api/tasks/" + missing, ownerCookie());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody())
                .contains("\"status\":404")
                .contains("\"code\":\"NOT_FOUND\"")
                .contains("\"path\":\"/management/api/tasks/" + missing + "\"");
        assertNoStackTrace(response.getBody());
    }

    @Test
    void invalidBusinessTaskIdIsValidationError() {
        ResponseEntity<String> response = get("/management/api/tasks/not-a-uuid", ownerCookie());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"field\":\"businessTaskId\"");
        assertNoStackTrace(response.getBody());
    }

    @Test
    void repeatedReadsReturnIdenticalDetailAndDoNotChangeJournals() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        long taskId = insertTask(businessTaskId, "Стабильность карточки", "ACCEPTED",
                OffsetDateTime.of(2026, 12, 5, 14, 0, 0, 0, ZoneOffset.UTC));
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 5, 14, 1, 0, 0, ZoneOffset.UTC), null);
        long tasks = tableCount("external_task");
        long operations = tableCount("incoming_operation");
        long executions = tableCount("execution");

        String first = getOk("/management/api/tasks/" + businessTaskId).toString();

        getOk("/management/api/tasks/" + businessTaskId);
        getOk("/management/api/tasks");
        assertThat(getOk("/management/api/tasks/" + businessTaskId).toString()).isEqualTo(first);
        assertThat(tableCount("external_task")).isEqualTo(tasks);
        assertThat(tableCount("incoming_operation")).isEqualTo(operations);
        assertThat(tableCount("execution")).isEqualTo(executions);
    }
}
