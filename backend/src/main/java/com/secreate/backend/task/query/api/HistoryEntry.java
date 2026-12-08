package com.secreate.backend.task.query.api;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Значимая запись истории задания (OpenAPI HistoryEntry). author — логин
 * пользователя либо технический источник SYSTEM; message — понятное
 * человекочитаемое описание без технических деталей обмена.
 */
public record HistoryEntry(
        OffsetDateTime at,
        HistoryEventType type,
        String author,
        String message,
        String reason,
        UUID businessTaskId,
        UUID operationId,
        UUID resultId) {
}
