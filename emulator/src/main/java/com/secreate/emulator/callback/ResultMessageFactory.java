package com.secreate.emulator.callback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;

/**
 * Построение канонического ResultMessage (docs/contracts/emulator-api.openapi.yaml):
 * идентичная семантика для callback основного приложения и элементов сверки.
 * success несёт payload, failure — errorMessage; operationId обязателен и равен
 * null для исправленного результата (source = CORRECTED); correlationId
 * опускается, когда не задан (схема не допускает null).
 */
@Component
public class ResultMessageFactory {

    private final ObjectMapper objectMapper;

    public ResultMessageFactory(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public JsonNode create(PendingDeliveryResult result) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("resultId", result.resultId().toString());
        message.put("businessTaskId", result.businessTaskId().toString());
        message.put("source", result.source());
        message.put("operationId", result.operationId() == null ? null : result.operationId().toString());
        message.put("outcome", result.outcome());
        if ("SUCCESS".equals(result.outcome())) {
            message.set("payload", readPayload(result.payloadJson()));
        } else {
            message.put("errorMessage", result.errorMessage());
        }
        message.put("occurredAt", result.occurredAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        message.put("sequence", result.seq());
        if (result.correlationId() != null) {
            message.put("correlationId", result.correlationId().toString());
        }
        return message;
    }

    private JsonNode readPayload(String payloadJson) {
        try {
            return objectMapper.readTree(payloadJson);
        } catch (Exception exception) {
            throw new IllegalStateException("Сохранённый payload результата не является JSON", exception);
        }
    }
}
