package com.secreate.backend.operator.actions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.security.api.ApiFieldError;

import java.util.ArrayList;
import java.util.List;

/**
 * Строгий разбор тела POST /api/operator/tasks/{id}/manual-close до входа в
 * транзакцию: reason обязателен, текстовый, после обрезки пробелов 1..1000
 * символов (ManualCloseRequest OpenAPI). Ошибки — 400 VALIDATION_ERROR с
 * fieldErrors; ключ идемпотентности при отказе не расходуется. Неизвестные
 * поля игнорируются, как в разборе создания задания.
 */
public class ManualCloseRequestParser {

    /** Проверенная причина закрытия: обрезана по краям, длина 1..1000. */
    public record ManualCloseRequest(String reason) {
    }

    private static final int MAX_REASON_LENGTH = 1000;
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public ManualCloseRequest parse(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR", "Тело запроса обязательно");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(rawBody);
        } catch (JsonProcessingException e) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR",
                    "Тело запроса не является корректным JSON");
        }
        if (root == null || !root.isObject()) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR",
                    "Тело запроса должно быть JSON-объектом");
        }

        List<ApiFieldError> errors = new ArrayList<>();
        String reason = readReason(root, errors);
        if (!errors.isEmpty()) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR", "Ошибка валидации запроса", errors);
        }
        return new ManualCloseRequest(reason);
    }

    private String readReason(JsonNode root, List<ApiFieldError> errors) {
        JsonNode node = root.get("reason");
        if (node == null || node.isNull()) {
            errors.add(new ApiFieldError("reason", "Поле обязательно", null));
            return null;
        }
        if (!node.isTextual()) {
            errors.add(new ApiFieldError("reason", "Значение должно быть строкой", null));
            return null;
        }
        String trimmed = node.asText().trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_REASON_LENGTH) {
            errors.add(new ApiFieldError("reason",
                    "Длина после обрезки пробелов должна быть от 1 до " + MAX_REASON_LENGTH + " символов", null));
            return null;
        }
        return trimmed;
    }
}
