package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.secreate.emulator.management.auth.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;

/**
 * JSON-представления ошибок создания исправленного результата (контракт
 * ErrorResponse) без stack trace и внутренних деталей. Совет имеет высший
 * приоритет, чтобы ошибки контроллера не пересекались с общим советом
 * управляющего контура (com.secreate.emulator.management).
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.emulator.management.correctedresult")
public class CorrectedResultApiExceptionHandler {

    @ExceptionHandler(CorrectedResultException.class)
    public ResponseEntity<ErrorResponse> correctedResult(CorrectedResultException exception,
                                                         HttpServletRequest request) {
        List<ErrorResponse.FieldViolation> fieldViolations = exception.fieldViolations() == null ? null
                : exception.fieldViolations().stream()
                        .map(violation -> new ErrorResponse.FieldViolation(violation.field(), violation.message()))
                        .toList();
        return ResponseEntity.status(exception.status())
                .body(ErrorResponse.of(request, exception.status(), exception.code(), exception.getMessage(),
                        fieldViolations));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> missingHeader(MissingRequestHeaderException exception,
                                                       HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Отсутствует обязательный заголовок " + exception.getHeaderName()));
    }

    @ExceptionHandler(jakarta.validation.ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> constraintViolation(
            jakarta.validation.ConstraintViolationException exception, HttpServletRequest request) {
        String message = exception.getConstraintViolations().stream()
                .map(violation -> violation.getMessage())
                .filter(part -> part != null && !part.isBlank())
                .findFirst()
                .orElse("Параметры запроса не прошли проверку");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR", message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> unreadableBody(HttpMessageNotReadableException exception,
                                                        HttpServletRequest request) {
        String message = exception.getCause() instanceof UnrecognizedPropertyException unrecognized
                ? "Неизвестное поле: " + unrecognized.getPropertyName()
                : "Тело запроса не является корректным JSON";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR", message));
    }
}