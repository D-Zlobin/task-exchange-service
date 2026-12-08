package com.secreate.emulator.management.read;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Строка реестра внешних заданий (контракт ExternalTaskSummary): бизнес-поля
 * задания, внешнее состояние приёма и независимые счётчики операций и
 * исполнений по заданию. Без внутреннего статуса очереди основного приложения.
 */
public record ExternalTaskSummary(
        UUID businessTaskId,
        String title,
        OffsetDateTime createdAt,
        String status,
        long operationsTotal,
        int executionsTotal) {
}
