package com.secreate.emulator.api;

import java.util.List;

/**
 * Ошибка валидации обязательных полей (422): собранные нарушения отдаются
 * в ErrorResponse.fieldErrors без раскрытия внутренних деталей.
 */
class RequestFieldValidationException extends RuntimeException {

    private final List<ErrorResponse.FieldError> fieldErrors;

    RequestFieldValidationException(List<ErrorResponse.FieldError> fieldErrors) {
        super("Ошибка валидации обязательных полей");
        this.fieldErrors = List.copyOf(fieldErrors);
    }

    List<ErrorResponse.FieldError> fieldErrors() {
        return fieldErrors;
    }
}
