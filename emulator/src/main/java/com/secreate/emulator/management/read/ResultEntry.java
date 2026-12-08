package com.secreate.emulator.management.read;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Строка журнала исходящих результатов (контракт ResultEntry): первичные и
 * исправленные результаты с дублями и задержками, монотонный sequence и
 * сводка доставки. Только чтение; записи журнала не изменяются.
 */
public record ResultEntry(
        long sequence,
        UUID resultId,
        UUID businessTaskId,
        UUID operationId,
        String outcome,
        String source,
        OffsetDateTime occurredAt,
        DeliveryInfo delivery) {

    /**
     * Сводка доставки результата (контракт DeliveryInfo): состояние, число
     * попыток (намеренные дубли увеличивают счётчик) и вычисляемые времена
     * последней попытки и последней успешной доставки.
     */
    public record DeliveryInfo(
            String status,
            long attempts,
            OffsetDateTime lastAttemptAt,
            OffsetDateTime deliveredAt) {
    }
}
