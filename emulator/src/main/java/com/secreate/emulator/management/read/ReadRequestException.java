package com.secreate.emulator.management.read;

import com.secreate.emulator.management.auth.ErrorResponse;

import java.util.List;

/**
 * Невалидные параметры read-only запроса управляющего API: отклоняются кодом
 * 400 VALIDATION_ERROR с машиночитаемыми ошибками полей.
 */
public class ReadRequestException extends RuntimeException {

    private final transient List<ErrorResponse.FieldViolation> fieldErrors;

    public ReadRequestException(String field, String message) {
        super(message);
        this.fieldErrors = List.of(new ErrorResponse.FieldViolation(field, message));
    }

    public List<ErrorResponse.FieldViolation> fieldErrors() {
        return fieldErrors;
    }
}
