package com.secreate.backend.task.query.api;

import java.util.List;

/**
 * Страница истории задания (OpenAPI HistoryPage = PageMeta + content).
 */
public record HistoryPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<HistoryEntry> content) {
}
