package com.secreate.backend.integration.results;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Строгая валидация сырого тела callback по схеме IntegrationResultMessage
 * основного OpenAPI: обязательные поля, типы, форматы uuid/date-time/int64,
 * условные требования payload/errorMessage по исходу, запрет лишних полей
 * (additionalProperties: false), operationId = null для source = CORRECTED.
 * Результат — либо сообщение, либо список нарушений для безопасной записи
 * inbound_errors (класс MALFORMED_PAYLOAD): бизнес-состояние не меняется.
 */
public class ResultMessageValidator {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "resultId", "businessTaskId", "source", "operationId", "outcome",
            "payload", "errorMessage", "occurredAt", "sequence", "correlationId");
    private static final Set<String> SOURCES = Set.of("EXECUTION", "CORRECTED");
    private static final Set<String> OUTCOMES = Set.of("SUCCESS", "FAILURE");
    private static final int MAX_ERROR_MESSAGE_LENGTH = 4000;

    public record ValidationOutcome(ResultMessage message, List<String> violations) {

        static ValidationOutcome accepted(ResultMessage message) {
            return new ValidationOutcome(message, List.of());
        }

        static ValidationOutcome rejected(List<String> violations) {
            return new ValidationOutcome(null, List.copyOf(violations));
        }

        public boolean valid() {
            return message != null;
        }
    }

    public ValidationOutcome validate(String rawBody) {
        JsonNode body = parse(rawBody);
        if (body == null) {
            return ValidationOutcome.rejected(List.of("Тело запроса не является корректным JSON-объектом"));
        }
        if (!body.isObject()) {
            return ValidationOutcome.rejected(List.of("Тело запроса должно быть JSON-объектом"));
        }

        List<String> violations = new ArrayList<>();
        Iterator<String> fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!ALLOWED_FIELDS.contains(field)) {
                violations.add("Недопустимое поле сообщения: " + field);
            }
        }

        UUID resultId = requiredUuid(body, "resultId", violations);
        UUID businessTaskId = requiredUuid(body, "businessTaskId", violations);
        String source = requiredEnum(body, "source", SOURCES, violations);
        String outcome = requiredEnum(body, "outcome", OUTCOMES, violations);
        OffsetDateTime occurredAt = requiredDateTime(body, "occurredAt", violations);
        Long sequence = requiredSequence(body, violations);

        UUID operationId = optionalUuid(body, "operationId", violations);
        UUID correlationId = optionalUuid(body, "correlationId", violations);

        String payloadJson = null;
        JsonNode payloadNode = body.get("payload");
        if (payloadNode != null && !payloadNode.isNull()) {
            if (!payloadNode.isObject()) {
                violations.add("Поле payload должно быть JSON-объектом");
            } else {
                payloadJson = payloadNode.toString();
            }
        }

        String errorMessage = optionalText(body, "errorMessage", violations);
        if (errorMessage != null && (errorMessage.isBlank()
                || errorMessage.length() > MAX_ERROR_MESSAGE_LENGTH)) {
            violations.add("Поле errorMessage должно быть непустым и короче "
                    + MAX_ERROR_MESSAGE_LENGTH + " символов");
        }

        if (outcome != null) {
            if ("SUCCESS".equals(outcome)) {
                if (payloadJson == null) {
                    violations.add("Исход SUCCESS требует непустой объект payload");
                }
                if (errorMessage != null) {
                    violations.add("Исход SUCCESS не допускает errorMessage");
                }
            } else {
                if (errorMessage == null) {
                    violations.add("Исход FAILURE требует непустой errorMessage");
                }
                if (payloadJson != null) {
                    violations.add("Исход FAILURE не допускает payload");
                }
            }
        }

        if (source != null && "CORRECTED".equals(source) && operationId != null) {
            violations.add("Исправленный результат (source = CORRECTED) должен иметь operationId = null");
        }

        if (!violations.isEmpty() || resultId == null || businessTaskId == null
                || occurredAt == null || sequence == null) {
            return ValidationOutcome.rejected(violations);
        }
        return ValidationOutcome.accepted(new ResultMessage(
                resultId, businessTaskId, source, operationId, outcome,
                payloadJson, errorMessage, occurredAt, sequence, correlationId));
    }

    /** Доступные идентификаторы из повреждённого, но разбираемого сообщения — для inbound_errors. */
    public ExtractedIds extractIdentifiers(String rawBody) {
        JsonNode body = parse(rawBody);
        if (body == null || !body.isObject()) {
            return new ExtractedIds(null, null, null);
        }
        return new ExtractedIds(
                readUuid(body.get("businessTaskId")),
                readUuid(body.get("operationId")),
                readUuid(body.get("resultId")));
    }

    /** Идентификаторы сообщения; null — поле отсутствует или не является UUID. */
    public record ExtractedIds(UUID businessTaskId, UUID operationId, UUID resultId) {
    }

    private JsonNode parse(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(rawBody);
        } catch (Exception e) {
            return null;
        }
    }

    private UUID requiredUuid(JsonNode body, String field, List<String> violations) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            violations.add("Отсутствует обязательное поле " + field);
            return null;
        }
        UUID value = readUuid(node);
        if (value == null) {
            violations.add("Поле " + field + " должно быть UUID");
        }
        return value;
    }

    private UUID optionalUuid(JsonNode body, String field, List<String> violations) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        UUID value = readUuid(node);
        if (value == null) {
            violations.add("Поле " + field + " должно быть UUID или null");
        }
        return value;
    }

    private UUID readUuid(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        try {
            return UUID.fromString(node.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String requiredEnum(JsonNode body, String field, Set<String> allowed, List<String> violations) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isTextual()) {
            violations.add("Отсутствует обязательное поле " + field);
            return null;
        }
        String value = node.asText();
        if (!allowed.contains(value)) {
            violations.add("Поле " + field + " имеет недопустимое значение: " + value);
            return null;
        }
        return value;
    }

    private OffsetDateTime requiredDateTime(JsonNode body, String field, List<String> violations) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isTextual()) {
            violations.add("Отсутствует обязательное поле " + field + " в формате date-time");
            return null;
        }
        OffsetDateTime value = readDateTime(node.asText());
        if (value == null) {
            violations.add("Поле " + field + " должно быть корректным ISO-8601 date-time");
        }
        return value;
    }

    private OffsetDateTime readDateTime(String text) {
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    private Long requiredSequence(JsonNode body, List<String> violations) {
        JsonNode node = body.get("sequence");
        if (node == null || node.isNull()) {
            violations.add("Отсутствует обязательное поле sequence");
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 0) {
            violations.add("Поле sequence должно быть целым int64 >= 0");
            return null;
        }
        return node.longValue();
    }

    private String optionalText(JsonNode body, String field, List<String> violations) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            violations.add("Поле " + field + " должно быть строкой");
            return null;
        }
        return node.asText();
    }
}
