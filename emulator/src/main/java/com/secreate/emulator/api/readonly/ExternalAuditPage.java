package com.secreate.emulator.api.readonly;

import java.util.List;

/**
 * Страница внешнего аудита действий владельца (контракт ExternalAuditPage):
 * content и метаданные пагинации (zero-based page, size, totalElements,
 * totalPages).
 */
public record ExternalAuditPage(
        List<AuditEntry> content,
        int page,
        int size,
        long totalElements,
        int totalPages) {

    static ExternalAuditPage of(List<AuditEntry> content, int page, int size, long totalElements) {
        return new ExternalAuditPage(content, page, size, totalElements,
                Math.toIntExact(Math.ceilDiv(totalElements, size)));
    }
}
