package com.secreate.backend.integration.reconciliation;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Представление запуска сверки по схеме ReconciliationRun основного OpenAPI:
 * идентификатор, время старта/завершения, статус, прозрачный курсор (позиция
 * последнего учтённого результата после запуска), число прочитанных результатов
 * и найденные расхождения.
 */
public record ReconciliationRunView(
        UUID runId,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        String status,
        String cursor,
        long fetchedResults,
        List<Discrepancy> discrepancies) {

    /** Расхождение по схеме ReconciliationDiscrepancy; идентификаторы nullable. */
    public record Discrepancy(String type, UUID businessTaskId, UUID resultId, String detail) {
    }
}
