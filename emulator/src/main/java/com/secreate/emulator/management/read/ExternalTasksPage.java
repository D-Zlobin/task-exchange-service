package com.secreate.emulator.management.read;

import java.util.List;

/**
 * Страница реестра внешних заданий (контракт ExternalTasksPage): content и
 * метаданные пагинации (zero-based page, size, totalElements, totalPages).
 */
public record ExternalTasksPage(
        List<ExternalTaskSummary> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {

    static ExternalTasksPage of(List<ExternalTaskSummary> content, int page, int size, long totalElements) {
        return new ExternalTasksPage(content, page, size, totalElements,
                Math.toIntExact(Math.ceilDiv(totalElements, size)));
    }
}
