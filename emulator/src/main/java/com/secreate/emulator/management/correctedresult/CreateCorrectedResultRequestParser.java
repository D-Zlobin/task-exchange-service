package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Явный разбор и валидация CreateCorrectedResultRequest. Как и в соседних
 * контурах (scenario, внешний приём), схема проверяется вручную: только поля
 * outcome, payload, errorMessage и occurredAt (additionalProperties: false);
 * исход из набора SUCCESS/FAILURE; occurredAt — корректная дата-время;
 * payload — JSON-объект ровно для SUCCESS, errorMessage — непустая строка
 * ровно для FAILURE (CHECK-ограничения схемы БД). Все нарушения собираются в
 * одну ошибку 400 с fieldErrors; ошибки валидации ключ идемпотентности не
 * расходуют.
 */
final class CreateCorrectedResultRequestParser {

    private static final int ERROR_MESSAGE_MAX_LENGTH = 4000;

    private static final Set<String> ALLOWED_FIELDS =
            Set.of("outcome", "payload", "errorMessage", "occurredAt");

    private CreateCorrectedResultRequestParser() {
    }

    static CreateCorrectedResultRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new CorrectedResultException(400, "VALIDATION_ERROR",
                    "Тело запроса должно быть JSON-объектом");
        }
        List<CorrectedResultException.FieldViolation> violations = new ArrayList<>();
        body.fieldNames().forEachRemaining(field -> {
            if (!ALLOWED_FIELDS.contains(field)) {
                violations.add(new CorrectedResultException.FieldViolation(field, "Неизвестное поле"));
            }
        });

        String outcome = text(body, "outcome");
        if (outcome == null || outcome.isBlank()) {
            violations.add(new CorrectedResultException.FieldViolation("outcome", "Исход обязателен"));
            outcome = null;
        } else {
            outcome = outcome.trim();
            if (!CreateCorrectedResultRequest.OUTCOME_SUCCESS.equals(outcome)
                    && !CreateCorrectedResultRequest.OUTCOME_FAILURE.equals(outcome)) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "outcome", "Недопустимый исход результата: " + outcome));
                outcome = null;
            }
        }

        OffsetDateTime occurredAt = null;
        JsonNode occurredAtNode = body.get("occurredAt");
        if (occurredAtNode == null || occurredAtNode.isNull()) {
            violations.add(new CorrectedResultException.FieldViolation(
                    "occurredAt", "Явное время наступления исхода обязательно"));
        } else if (!occurredAtNode.isTextual()) {
            violations.add(new CorrectedResultException.FieldViolation(
                    "occurredAt", "occurredAt должен быть строкой date-time"));
        } else {
            try {
                occurredAt = OffsetDateTime.parse(occurredAtNode.asText());
            } catch (DateTimeParseException exception) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "occurredAt", "occurredAt должен быть корректной датой-временем UTC"));
            }
        }

        JsonNode payload = body.get("payload");
        if (payload != null && payload.isNull()) {
            payload = null;
        }
        JsonNode errorMessageNode = body.get("errorMessage");
        String errorMessage = text(body, "errorMessage");
        if (errorMessageNode != null && !errorMessageNode.isNull() && !errorMessageNode.isTextual()) {
            violations.add(new CorrectedResultException.FieldViolation(
                    "errorMessage", "errorMessage должен быть строкой"));
        }

        if (CreateCorrectedResultRequest.OUTCOME_SUCCESS.equals(outcome)) {
            if (payload == null) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "payload", "payload обязателен для успешного результата"));
            } else if (!payload.isObject()) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "payload", "payload должен быть JSON-объектом"));
            }
            if (errorMessage != null) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "errorMessage", "errorMessage не допускается для успешного результата"));
            }
        }
        if (CreateCorrectedResultRequest.OUTCOME_FAILURE.equals(outcome)) {
            if (errorMessage == null || errorMessage.isBlank()) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "errorMessage", "errorMessage обязателен для результата с ошибкой исполнения"));
            } else if (errorMessage.length() > ERROR_MESSAGE_MAX_LENGTH) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "errorMessage", "errorMessage не длиннее " + ERROR_MESSAGE_MAX_LENGTH + " символов"));
            }
            if (payload != null) {
                violations.add(new CorrectedResultException.FieldViolation(
                        "payload", "payload не допускается для результата с ошибкой исполнения"));
            }
        }

        if (!violations.isEmpty()) {
            throw new CorrectedResultException(400, "VALIDATION_ERROR",
                    "Поля запроса не прошли проверку", violations);
        }
        return new CreateCorrectedResultRequest(outcome, payload, errorMessage, occurredAt);
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }
}