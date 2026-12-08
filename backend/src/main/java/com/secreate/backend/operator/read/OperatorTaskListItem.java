package com.secreate.backend.operator.read;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.secreate.backend.task.query.api.ExchangeState;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Строка общего технического реестра GET /api/operator/tasks (OpenAPI
 * OperatorTaskListItem). errorClass опционален и не nullable по контракту:
 * при отсутствии ошибки поле не сериализуется; nextAttemptAt — nullable.
 */
public record OperatorTaskListItem(
        UUID businessTaskId,
        String title,
        OffsetDateTime createdAt,
        String initiatorLogin,
        ExchangeState exchangeState,
        ActualOutcome actualOutcome,
        @JsonInclude(JsonInclude.Include.NON_NULL) ErrorClass errorClass,
        int attemptCount,
        OffsetDateTime nextAttemptAt,
        boolean manuallyClosed) {
}
