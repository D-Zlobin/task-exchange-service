package com.secreate.emulator.management.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Стандартное тело ошибки управляющего API консоли (контракт ErrorResponse):
 * без stack trace, секретов и внутренних деталей.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String timestamp,
        int status,
        String code,
        String message,
        String path,
        List<FieldViolation> fieldErrors) {

    public record FieldViolation(String field, String message) {
    }

    public static ErrorResponse of(HttpServletRequest request, int status, String code, String message) {
        return new ErrorResponse(timestampUtc(), status, code, message, request.getRequestURI(), null);
    }

    public static ErrorResponse of(HttpServletRequest request, int status, String code, String message,
                                   List<FieldViolation> fieldErrors) {
        return new ErrorResponse(timestampUtc(), status, code, message, request.getRequestURI(), fieldErrors);
    }

    private static String timestampUtc() {
        return OffsetDateTime.now(Clock.systemUTC())
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
