package com.secreate.backend.operator.read;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;

import java.util.List;

/**
 * Предметная ошибка read API оператора: HTTP-статус, машинный код и
 * опциональные ошибки полей для единого ErrorResponse без stack trace
 * и секретов.
 */
public class OperatorReadException extends RuntimeException {

    private final int status;
    private final ErrorCode code;
    private final List<FieldError> fieldErrors;

    public OperatorReadException(int status, ErrorCode code, String message) {
        this(status, code, message, List.of());
    }

    public OperatorReadException(int status, ErrorCode code, String message, List<FieldError> fieldErrors) {
        super(message);
        this.status = status;
        this.code = code;
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    public int status() {
        return status;
    }

    public ErrorCode code() {
        return code;
    }

    public List<FieldError> fieldErrors() {
        return fieldErrors;
    }
}
