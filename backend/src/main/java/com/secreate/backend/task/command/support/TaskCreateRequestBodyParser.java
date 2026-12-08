package com.secreate.backend.task.command.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.domain.TaskCommandException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Строгий разбор сырого JSON тела POST /api/tasks до входа в транзакцию:
 * типы проверяются по узлам дерева (без коэрции скаляров), UUID валидируются
 * канонической формой. Любая ошибка — 400 VALIDATION_ERROR с fieldErrors;
 * ключ идемпотентности при этом не расходуется.
 */
public class TaskCreateRequestBodyParser {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private static final ObjectMapperHolder MAPPER = new ObjectMapperHolder();

    public TaskCreateRequest parse(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new TaskCommandException(400, ErrorCode.VALIDATION_ERROR, "Тело запроса обязательно");
        }
        JsonNode root;
        try {
            root = MAPPER.get().readTree(rawBody);
        } catch (JsonProcessingException e) {
            throw new TaskCommandException(400, ErrorCode.VALIDATION_ERROR, "Тело запроса не является корректным JSON");
        }
        if (root == null || !root.isObject()) {
            throw new TaskCommandException(400, ErrorCode.VALIDATION_ERROR, "Тело запроса должно быть JSON-объектом");
        }

        List<FieldError> errors = new ArrayList<>();
        String title = readRequiredString(root, "title", 255, errors);
        String description = readRequiredString(root, "description", 4000, errors);
        UUID draftId = readOptionalUuid(root, "draftId", errors);
        UUID correctedFromTaskId = readOptionalUuid(root, "correctedFromTaskId", errors);

        if (!errors.isEmpty()) {
            throw new TaskCommandException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса", errors);
        }
        return new TaskCreateRequest(title, description, draftId, correctedFromTaskId);
    }

    private String readRequiredString(JsonNode root, String field, int maxLength, List<FieldError> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            errors.add(new FieldError(field, "Поле обязательно"));
            return null;
        }
        if (!node.isTextual()) {
            errors.add(new FieldError(field, "Значение должно быть строкой"));
            return null;
        }
        String value = node.asText();
        if (value.isEmpty() || value.length() > maxLength) {
            errors.add(new FieldError(field, "Длина должна быть от 1 до " + maxLength + " символов"));
            return null;
        }
        return value;
    }

    private UUID readOptionalUuid(JsonNode root, String field, List<FieldError> errors) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual() || !UUID_PATTERN.matcher(node.asText()).matches()) {
            errors.add(new FieldError(field, "Значение должно быть UUID"));
            return null;
        }
        return UUID.fromString(node.asText());
    }

    private static final class ObjectMapperHolder {
        private final JsonMapper mapper = JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();

        JsonMapper get() {
            return mapper;
        }
    }
}
