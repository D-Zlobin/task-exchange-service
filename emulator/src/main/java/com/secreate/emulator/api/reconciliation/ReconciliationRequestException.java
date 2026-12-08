package com.secreate.emulator.api.reconciliation;

import com.secreate.emulator.api.ErrorResponse;

import java.util.List;

/**
 * Нарушение контракта параметров сверки (after/limit): отклоняется ответом 400
 * с fieldErrors по общей схеме ErrorResponse, чтение журнала не выполняется.
 */
public class ReconciliationRequestException extends RuntimeException {

    private final transient List<ErrorResponse.FieldError> fieldErrors;

    public ReconciliationRequestException(String field, String message) {
        super(message);
        this.fieldErrors = List.of(new ErrorResponse.FieldError(field, message));
    }

    public List<ErrorResponse.FieldError> fieldErrors() {
        return fieldErrors;
    }
}
