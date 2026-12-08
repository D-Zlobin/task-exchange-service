package com.secreate.backend.integration.inbounderrors;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Элемент общего реестра входящих ошибок (схема InboundErrorListItem
 * основного OpenAPI). id — публичный UUID записи (V6), не внутренний ключ.
 * reprocessable = false для неаутентифицированных сообщений (обработка в обход
 * проверки запрещена) и для уже разрешённых записей.
 */
public record InboundErrorListItem(
        UUID id,
        OffsetDateTime receivedAt,
        String status,
        String errorClass,
        UUID businessTaskId,
        UUID operationId,
        UUID resultId,
        String message,
        boolean reprocessable) {
}
