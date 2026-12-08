package com.secreate.backend.task.command.api;

/**
 * Машинные коды ошибок основного API (OpenAPI основного приложения, ErrorResponse).
 */
public enum ErrorCode {

    VALIDATION_ERROR,
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    CONFLICT,
    IDEMPOTENCY_CONFLICT,
    INVALID_STATE_TRANSITION,
    EXTERNAL_READ_ERROR,
    INTERNAL_ERROR
}
