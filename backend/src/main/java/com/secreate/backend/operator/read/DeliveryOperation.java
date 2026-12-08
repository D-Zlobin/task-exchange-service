package com.secreate.backend.operator.read;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Операция доставки в журнале GET /api/operator/tasks/{id}/operations
 * (OpenAPI DeliveryOperation): новый operation_id на каждую физическую
 * отправку, correlation ID, запрос, ответ или ошибка, длительность.
 * Секреты в журнал не сохраняются и не возвращаются.
 */
public record DeliveryOperation(
        UUID operationId,
        UUID businessTaskId,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        Long durationMs,
        OperationOutcome outcome,
        JsonNode requestPayload,
        JsonNode responsePayload,
        String errorMessage,
        UUID correlationId) {

    /**
     * Исход обработки операции (OpenAPI OperationOutcome): временные классы
     * ошибок доставки отображаются в TEMPORARY_ERROR, постоянный отказ
     * содержимого и неразбираемый ответ — в PERMANENT_REJECTION.
     */
    public enum OperationOutcome {
        ACCEPTED,
        TEMPORARY_ERROR,
        PERMANENT_REJECTION
    }
}
