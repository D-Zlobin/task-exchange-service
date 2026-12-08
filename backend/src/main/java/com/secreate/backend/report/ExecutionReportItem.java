package com.secreate.backend.report;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Строка отчёта фактического успеха (OpenAPI ExecutionReportItem): задание,
 * чья актуальная полученная запись результата имеет исход SUCCESS.
 * occurredAt/succeededAt — время наступления и получения актуального
 * успешного результата (UTC). Ручное закрытие, предшествовавшее успеху,
 * отражается признаком manualClosePreceded и данными закрытия и не отменяет
 * включение в отчёт.
 */
public record ExecutionReportItem(
        UUID businessTaskId,
        String title,
        String initiatorLogin,
        OffsetDateTime occurredAt,
        OffsetDateTime succeededAt,
        boolean manualClosePreceded,
        OffsetDateTime manualClosedAt,
        String manualCloseReason) {
}
