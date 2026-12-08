package com.secreate.backend.operator.actions;

import com.secreate.backend.security.api.ApiFieldError;

import java.util.List;

/**
 * Отказ ручного действия оператора: HTTP-статус и машинный код общего формата
 * ErrorResponse (VALIDATION_ERROR, UNAUTHORIZED, NOT_FOUND, CONFLICT,
 * IDEMPOTENCY_CONFLICT, INVALID_STATE_TRANSITION). Stack trace и внутренние
 * детали в ответ не попадают.
 */
public class OperatorTaskActionException extends RuntimeException {

    private final int status;
    private final String code;
    private final List<ApiFieldError> fieldErrors;

    public OperatorTaskActionException(int status, String code, String message) {
        this(status, code, message, List.of());
    }

    public OperatorTaskActionException(int status, String code, String message,
                                       List<ApiFieldError> fieldErrors) {
        super(message);
        this.status = status;
        this.code = code;
        this.fieldErrors = fieldErrors == null ? List.of() : List.copyOf(fieldErrors);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public List<ApiFieldError> fieldErrors() {
        return fieldErrors;
    }
}
