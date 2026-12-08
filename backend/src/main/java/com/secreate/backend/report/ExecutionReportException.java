package com.secreate.backend.report;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;

import java.util.List;

/**
 * Предметная ошибка отчёта фактического успеха: HTTP-статус, машинный код и
 * опциональные ошибки полей для единого ErrorResponse без stack trace
 * и секретов.
 */
public class ExecutionReportException extends RuntimeException {

    private final int status;
    private final ErrorCode code;
    private final List<FieldError> fieldErrors;

    public ExecutionReportException(int status, ErrorCode code, String message) {
        this(status, code, message, List.of());
    }

    public ExecutionReportException(int status, ErrorCode code, String message, List<FieldError> fieldErrors) {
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
