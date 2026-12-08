package com.secreate.emulator.callback;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Сохранённый результат, готовый к исходящей доставке: полный набор полей
 * контрактного ResultMessage плюс служебные колонки журнала доставки. Читается
 * независимо от того, каким кодом создана запись результата (приём, пресеты,
 * исправленный результат владельца).
 *
 * @param seq монотонный порядок результата (курсор сверки), JSON sequence
 * @param operationId исходная входящая операция; null для исправленного результата
 * @param payloadJson содержимое успешного результата (jsonb как текст); null при FAILURE
 * @param errorMessage понятная ошибка исполнения; null при SUCCESS
 * @param correlationId техническая корреляция callback; опционально
 */
public record PendingDeliveryResult(
        long seq,
        UUID resultId,
        UUID businessTaskId,
        UUID operationId,
        String source,
        String outcome,
        String payloadJson,
        String errorMessage,
        OffsetDateTime occurredAt,
        UUID correlationId,
        String deliveryMode,
        String deliveryStatus) {
}
