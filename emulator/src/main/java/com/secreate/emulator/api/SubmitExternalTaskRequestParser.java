package com.secreate.emulator.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Явный разбор и валидация SubmitExternalTaskRequest. Аннотационный путь
 * Jackson для record не гарантирует отклонения неизвестных полей, поэтому
 * схема проверяется вручную: состав полей и JSON-типы — строго по контракту.
 */
final class SubmitExternalTaskRequestParser {

    private static final Set<String> ALLOWED_FIELDS =
            Set.of("businessTaskId", "operationId", "title", "description", "correlationId");

    private SubmitExternalTaskRequestParser() {
    }

    static SubmitExternalTaskRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new MalformedRequestException("Тело запроса должно быть JSON-объектом");
        }
        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            if (!ALLOWED_FIELDS.contains(fieldNames.next())) {
                throw new MalformedRequestException("Запрос содержит поле вне схемы");
            }
        }

        UUID businessTaskId = requiredUuid(body, "businessTaskId");
        UUID operationId = requiredUuid(body, "operationId");
        UUID correlationId = optionalUuid(body, "correlationId");

        List<ErrorResponse.FieldError> fieldErrors = new ArrayList<>();
        String title = requiredString(body, "title", 255, fieldErrors);
        String description = requiredString(body, "description", 4000, fieldErrors);
        if (!fieldErrors.isEmpty()) {
            throw new RequestFieldValidationException(fieldErrors);
        }
        return new SubmitExternalTaskRequest(businessTaskId, operationId, title, description, correlationId);
    }

    private static UUID requiredUuid(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            throw new MalformedRequestException("Отсутствует обязательное поле " + field);
        }
        return uuidValue(node, field);
    }

    private static UUID optionalUuid(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        return uuidValue(node, field);
    }

    private static UUID uuidValue(JsonNode node, String field) {
        if (!node.isTextual()) {
            throw new MalformedRequestException("Поле " + field + " должно быть строкой UUID");
        }
        try {
            return UUID.fromString(node.asText());
        } catch (IllegalArgumentException exception) {
            throw new MalformedRequestException("Поле " + field + " должно быть строкой UUID");
        }
    }

    private static String requiredString(JsonNode body, String field, int maxLength,
                                         List<ErrorResponse.FieldError> fieldErrors) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            fieldErrors.add(new ErrorResponse.FieldError(field, "Поле обязательно"));
            return null;
        }
        if (!node.isTextual()) {
            throw new MalformedRequestException("Поле " + field + " должно быть строкой");
        }
        String value = node.asText();
        if (value.isBlank()) {
            fieldErrors.add(new ErrorResponse.FieldError(field, "Поле обязательно и не должно быть пустым"));
            return null;
        }
        if (value.length() > maxLength) {
            fieldErrors.add(new ErrorResponse.FieldError(field, "Длина не должна превышать " + maxLength + " символов"));
            return null;
        }
        return value;
    }
}
