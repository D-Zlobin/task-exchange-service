package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * Ответ сверки GET /external-api/results по схеме ReconciliationResultsResponse:
 * элементы items — канонические ResultMessage (идентичные payload callback),
 * nextCursor — sequence, с которого начинается следующая выборка (при пустой
 * выборке равен переданному after), hasMore — признак результатов за пределами
 * текущей выборки.
 */
public record ReconciliationResultsResponse(List<JsonNode> items, long nextCursor, boolean hasMore) {
}
