package com.secreate.backend.operator.read;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Входящее сообщение результата в хронологии
 * GET /api/operator/tasks/{id}/results (OpenAPI InboundResult): каждое
 * фактическое получение — отдельная запись, включая дубли result_id и
 * сообщения с более ранним occurredAt; актуальным является последнее по
 * receiveSeq независимо от occurredAt.
 */
public record InboundResult(
        UUID resultId,
        UUID businessTaskId,
        UUID operationId,
        ResultOutcome outcome,
        JsonNode payload,
        OffsetDateTime occurredAt,
        OffsetDateTime receivedAt,
        long receiveSeq,
        ResultChannel channel) {

    /** Исход внешнего сообщения результата (OpenAPI ResultOutcome). */
    public enum ResultOutcome {
        SUCCESS,
        FAILURE
    }

    /** Канал получения результата основным приложением (OpenAPI ResultChannel). */
    public enum ResultChannel {
        CALLBACK,
        RECONCILIATION
    }
}
