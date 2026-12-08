package com.secreate.emulator.management.read;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Запись независимого журнала фактических бизнес-исполнений (контракт
 * ExecutionEntry): на один businessTaskId существует не более одной записи.
 */
public record ExecutionEntry(
        long executionId,
        UUID businessTaskId,
        String outcome,
        OffsetDateTime occurredAt) {
}
