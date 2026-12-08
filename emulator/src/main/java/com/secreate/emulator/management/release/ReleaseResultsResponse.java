package com.secreate.emulator.management.release;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Результат исполнения команды release: факт доставки по каждому элементу
 * запроса в исходном порядке, включая намеренные дубли.
 */
public record ReleaseResultsResponse(List<Delivery> deliveries) {

    public record Delivery(UUID resultId, OffsetDateTime deliveredAt) {
    }
}
