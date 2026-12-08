package com.secreate.emulator.management.read;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Запись внешнего журнала входящих операций (контракт ExternalOperationEntry):
 * отдельная операция с новым operationId на каждую доставку, включая повторы
 * одного businessTaskId. Причина отказа заполнена только для исхода
 * PERMANENT_REJECTION; для остальных исходов равна null.
 */
public record ExternalOperationEntry(
        UUID operationId,
        UUID businessTaskId,
        OffsetDateTime receivedAt,
        UUID correlationId,
        String outcome,
        String rejectionReason) {
}
