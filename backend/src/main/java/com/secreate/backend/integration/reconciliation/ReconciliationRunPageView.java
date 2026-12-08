package com.secreate.backend.integration.reconciliation;

import java.util.List;

/**
 * Страница журнала запусков сверки по схеме ReconciliationRunPage основного
 * OpenAPI (PageMeta + content).
 */
public record ReconciliationRunPageView(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<ReconciliationRunView> content) {
}
