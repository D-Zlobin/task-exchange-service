package com.secreate.backend.task.query.api;

import java.util.List;

/**
 * Страница реестра заданий (OpenAPI TaskPage = PageMeta + content).
 */
public record TaskPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<TaskListItem> content) {
}
