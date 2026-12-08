package com.secreate.emulator.api;

import java.util.UUID;

/**
 * Тело POST /external-api/tasks по контракту emulator-api.openapi.yaml
 * (SubmitExternalTaskRequest). Схема и семантика полей проверяются явным
 * парсером {@link SubmitExternalTaskRequestParser}: повреждённая схема — 400,
 * нарушение обязательности/длин — 422 с fieldErrors.
 */
public record SubmitExternalTaskRequest(
        UUID businessTaskId,
        UUID operationId,
        String title,
        String description,
        UUID correlationId
) {
}
