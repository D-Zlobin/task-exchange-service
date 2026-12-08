package com.secreate.backend.integration.inbounderrors;

import java.time.OffsetDateTime;

/**
 * Запись истории обработки входящей ошибки (элемент processingHistory схемы
 * InboundErrorDetails). action — InboundErrorHistoryAction: RECEIVED,
 * REPROCESS_ATTEMPTED, REPROCESS_SUCCEEDED, RESOLVED. actor — логин оператора
 * либо SYSTEM для системного приёма.
 */
public record ProcessingHistoryEntry(
        OffsetDateTime at,
        String actor,
        String action,
        String message,
        String reason) {
}
