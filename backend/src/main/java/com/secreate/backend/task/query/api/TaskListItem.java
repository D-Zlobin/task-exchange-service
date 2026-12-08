package com.secreate.backend.task.query.api;

import com.secreate.backend.task.command.api.TaskDetails;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Строка реестра GET /api/tasks (OpenAPI TaskListItem). exchangeState и
 * actualOutcome — только для руководителя; инициатор видит пользовательский
 * userStatus, а технические поля сериализуются как null.
 */
public record TaskListItem(
        UUID businessTaskId,
        String title,
        OffsetDateTime createdAt,
        String initiatorLogin,
        TaskDetails.UserStatus userStatus,
        ExchangeState exchangeState,
        TaskDetails.ActualResult.ActualOutcome actualOutcome,
        UUID correctedFromTaskId) {
}
