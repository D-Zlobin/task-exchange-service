package com.secreate.backend.report;

import java.util.List;

/**
 * Страница отчёта фактического успеха (OpenAPI ExecutionReportPage =
 * PageMeta + content).
 */
public record ExecutionReportPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<ExecutionReportItem> content) {
}
