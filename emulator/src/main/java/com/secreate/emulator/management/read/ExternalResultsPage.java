package com.secreate.emulator.management.read;

import java.util.List;

/**
 * Страница журнала исходящих результатов и их доставки (контракт
 * ExternalResultsPage).
 */
public record ExternalResultsPage(
        List<ResultEntry> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {

    static ExternalResultsPage of(List<ResultEntry> content, int page, int size, long totalElements) {
        return new ExternalResultsPage(content, page, size, totalElements,
                Math.toIntExact(Math.ceilDiv(totalElements, size)));
    }
}
