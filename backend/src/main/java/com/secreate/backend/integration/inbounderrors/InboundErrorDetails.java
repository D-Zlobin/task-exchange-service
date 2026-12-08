package com.secreate.backend.integration.inbounderrors;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Карточка входящей ошибки (схема InboundErrorDetails = InboundErrorListItem +
 * sanitizedPayload, diagnostics, linkedBusinessTaskId, processingHistory).
 * Payload очищен при приёме: заголовки аутентификации и секреты в реестр не
 * попадают (main-db §3.10).
 */
public record InboundErrorDetails(
        UUID id,
        OffsetDateTime receivedAt,
        String status,
        String errorClass,
        UUID businessTaskId,
        UUID operationId,
        UUID resultId,
        String message,
        boolean reprocessable,
        JsonNode sanitizedPayload,
        String diagnostics,
        UUID linkedBusinessTaskId,
        List<ProcessingHistoryEntry> processingHistory) {
}
