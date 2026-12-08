package com.secreate.backend.operator.read;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.secreate.backend.task.query.api.ExchangeState;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Техническая карточка задания оператора (OpenAPI OperatorTaskDetails):
 * бизнес-поля только для чтения, состояние обмена и фактического исполнения,
 * следующая попытка, число отправок, приём и ручное закрытие. Контракт этого
 * DTO согласован с WP-03-10: ответы retry/manual-close возвращают ту же
 * проекцию через {@link OperatorTaskReadService#details(UUID)}.
 * lastErrorClass опционален и не nullable по контракту — при отсутствии
 * ошибки поле не сериализуется.
 */
public record OperatorTaskDetails(
        UUID businessTaskId,
        String title,
        String description,
        String initiatorLogin,
        OffsetDateTime createdAt,
        UUID correctedFromTaskId,
        ExchangeState exchangeState,
        ActualOutcome actualOutcome,
        @JsonInclude(JsonInclude.Include.NON_NULL) ErrorClass lastErrorClass,
        String lastErrorMessage,
        int attemptCount,
        OffsetDateTime nextAttemptAt,
        boolean acceptConfirmed,
        OffsetDateTime acceptConfirmedAt,
        ManualClose manuallyClosed) {

    /** Факт ручного закрытия: первая причина, автор и время не переписываются. */
    public record ManualClose(String closedBy, OffsetDateTime closedAt, String reason) {
    }
}
