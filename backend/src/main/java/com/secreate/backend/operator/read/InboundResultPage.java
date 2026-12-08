package com.secreate.backend.operator.read;

import java.util.List;

/**
 * Страница хронологии входящих результатов (OpenAPI InboundResultPage =
 * PageMeta + content).
 */
public record InboundResultPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<InboundResult> content) {
}
