package com.secreate.emulator.management.correctedresult;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Ответ на создание исправленного результата (контракт CreatedResultView):
 * новая запись журнала с новым resultId и монотонным sequence; source всегда
 * CORRECTED — исправленный результат фиксирует новое внешнее сообщение, а не
 * повторное бизнес-исполнение. occurredAt приведён к UTC, поэтому сохранённый
 * снапшот идемпотентного повтора возвращается побайтово.
 */
public record CreatedResultView(
        UUID resultId,
        UUID businessTaskId,
        String outcome,
        String source,
        OffsetDateTime occurredAt,
        long sequence) {
}