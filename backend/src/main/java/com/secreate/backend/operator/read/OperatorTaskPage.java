package com.secreate.backend.operator.read;

import java.util.List;

/**
 * Страница технического реестра оператора (OpenAPI OperatorTaskPage =
 * PageMeta + content).
 */
public record OperatorTaskPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<OperatorTaskListItem> content) {
}
