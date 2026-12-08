package com.secreate.emulator.management.read;

import java.util.List;

/**
 * Страница независимого журнала бизнес-исполнений (контракт ExternalExecutionsPage).
 */
public record ExternalExecutionsPage(
        List<ExecutionEntry> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {

    static ExternalExecutionsPage of(List<ExecutionEntry> content, int page, int size, long totalElements) {
        return new ExternalExecutionsPage(content, page, size, totalElements,
                Math.toIntExact(Math.ceilDiv(totalElements, size)));
    }
}
