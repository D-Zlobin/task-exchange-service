package com.secreate.backend.integration.results;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Провалидированное по схеме IntegrationResultMessage входящее сообщение
 * результата (docs/contracts/main-api.openapi.yaml). Поля строго типизированы:
 * не прошедшие валидацию сообщения сюда не доходят и уходят в inbound_errors.
 */
public record ResultMessage(
        UUID resultId,
        UUID businessTaskId,
        String source,
        UUID operationId,
        String outcome,
        String payloadJson,
        String errorMessage,
        OffsetDateTime occurredAt,
        long sequence,
        UUID correlationId) {

    public boolean success() {
        return "SUCCESS".equals(outcome);
    }
}
