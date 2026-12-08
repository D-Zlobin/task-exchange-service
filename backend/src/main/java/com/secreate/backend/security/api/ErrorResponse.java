package com.secreate.backend.security.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Общий формат ошибки основного API (схема ErrorResponse OpenAPI): timestamp
 * UTC, HTTP status, машинный code, понятный message, path и необязательные
 * fieldErrors. Stack trace, секреты и внутренние детали не включаются.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        List<ApiFieldError> fieldErrors) {

    public static ErrorResponse of(int status, String code, String message, String path) {
        return new ErrorResponse(Instant.now(), status, code, message, path, null);
    }

    public static ErrorResponse withFieldErrors(int status, String code, String message,
                                                String path, List<ApiFieldError> fieldErrors) {
        return new ErrorResponse(Instant.now(), status, code, message, path, fieldErrors);
    }
}
