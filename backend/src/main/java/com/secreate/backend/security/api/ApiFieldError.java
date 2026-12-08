package com.secreate.backend.security.api;

/**
 * Ошибка конкретного поля запроса (схема FieldError OpenAPI).
 */
public record ApiFieldError(String field, String message, String code) {
}
