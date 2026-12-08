package com.secreate.backend.operator.read;

import java.util.List;

/**
 * Страница журнала операций доставки (OpenAPI DeliveryOperationPage =
 * PageMeta + content).
 */
public record DeliveryOperationPage(
        int page,
        int size,
        long totalElements,
        int totalPages,
        List<DeliveryOperation> content) {
}
