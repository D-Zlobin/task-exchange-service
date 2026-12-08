package com.secreate.backend.task.command.api;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Единый формат ошибки основного API (OpenAPI ErrorResponse):
 * timestamp (UTC), HTTP status, машинный code, понятный message, path запроса
 * и необязательные fieldErrors. Без stack trace и внутренних деталей.
 */
public record ErrorResponse(
        OffsetDateTime timestamp,
        int status,
        String code,
        String message,
        String path,
        List<FieldError> fieldErrors) {

    public static ErrorResponse of(int status, ErrorCode code, String message, String path,
                                   List<FieldError> fieldErrors) {
        return new ErrorResponse(OffsetDateTime.now(), status, code.name(), message, path,
                fieldErrors == null ? List.of() : List.copyOf(fieldErrors));
    }

    public static ErrorResponse of(int status, ErrorCode code, String message, String path) {
        return of(status, code, message, path, List.of());
    }
}
