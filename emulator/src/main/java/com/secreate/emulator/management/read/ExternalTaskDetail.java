package com.secreate.emulator.management.read;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Карточка внешнего задания (контракт ExternalTaskDetail): состояние приёма и
 * фактический исход бизнес-исполнения; исполнение равно null, если задание ещё
 * не исполнялось. Бизнес-поля и журналы только для чтения.
 */
public record ExternalTaskDetail(
        UUID businessTaskId,
        String title,
        String description,
        OffsetDateTime createdAt,
        String status,
        long operationsTotal,
        int executionsTotal,
        ExecutionFact execution) {

    /**
     * Факт бизнес-исполнения: технический суррогатный идентификатор записи,
     * исход и время наступления исхода (UTC).
     */
    public record ExecutionFact(long executionId, String outcome, OffsetDateTime occurredAt) {
    }
}
