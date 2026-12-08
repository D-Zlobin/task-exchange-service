package com.secreate.emulator.management.release;

import java.util.List;

/**
 * Ошибка контура ручной доставки результатов: стабильный машинный код и HTTP
 * статус контрактного ErrorResponse без stack trace и внутренних деталей.
 */
public class ReleaseException extends RuntimeException {

    private final int status;
    private final String code;
    private final List<FieldViolation> fieldViolations;

    public ReleaseException(int status, String code, String message) {
        this(status, code, message, null);
    }

    public ReleaseException(int status, String code, String message, List<FieldViolation> fieldViolations) {
        super(message);
        this.status = status;
        this.code = code;
        this.fieldViolations = fieldViolations;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public List<FieldViolation> fieldViolations() {
        return fieldViolations;
    }

    public record FieldViolation(String field, String message) {
    }
}
