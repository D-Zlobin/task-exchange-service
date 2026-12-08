package com.secreate.emulator.management.read;

import java.util.List;

/**
 * Страница внешнего журнала входящих операций (контракт ExternalOperationsPage).
 */
public record ExternalOperationsPage(
        List<ExternalOperationEntry> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {

    static ExternalOperationsPage of(List<ExternalOperationEntry> content, int page, int size,
                                     long totalElements) {
        return new ExternalOperationsPage(content, page, size, totalElements,
                Math.toIntExact(Math.ceilDiv(totalElements, size)));
    }
}
