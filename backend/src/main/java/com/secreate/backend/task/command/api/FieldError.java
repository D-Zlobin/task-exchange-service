package com.secreate.backend.task.command.api;

/**
 * Ошибка отдельного поля запроса (OpenAPI FieldError).
 */
public record FieldError(String field, String message, String code) {

    public FieldError(String field, String message) {
        this(field, message, null);
    }
}
