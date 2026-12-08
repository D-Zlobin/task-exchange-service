package com.secreate.backend.integration.inbounderrors;

import java.util.List;

/**
 * Страница общего реестра входящих ошибок (OpenAPI InboundErrorPage =
 * PageMeta + content).
 */
public record InboundErrorPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<InboundErrorListItem> content) {
}
