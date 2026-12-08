package com.secreate.emulator.management.release;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.secreate.emulator.management.auth.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.List;

/**
 * JSON-представления ошибок ручной доставки результатов (контракт
 * ErrorResponse) без stack trace и внутренних деталей. Совет имеет высший
 * приоритет, чтобы ошибки контроллера release не пересекались с общим
 * советом управляющего контура (com.secreate.emulator.management).
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.emulator.management.release")
public class ReleaseApiExceptionHandler {

    @ExceptionHandler(ReleaseException.class)
    public ResponseEntity<ErrorResponse> release(ReleaseException exception, HttpServletRequest request) {
        List<ErrorResponse.FieldViolation> fieldViolations = exception.fieldViolations() == null ? null
                : exception.fieldViolations().stream()
                        .map(violation -> new ErrorResponse.FieldViolation(violation.field(), violation.message()))
                        .toList();
        return ResponseEntity.status(exception.status())
                .body(ErrorResponse.of(request, exception.status(), exception.code(), exception.getMessage(),
                        fieldViolations));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> validation(MethodArgumentNotValidException exception,
                                                    HttpServletRequest request) {
        List<ErrorResponse.FieldViolation> violations = exception.getBindingResult().getFieldErrors().stream()
                .map(this::violation)
                .toList();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Поля запроса не прошли проверку", violations));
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

    private ErrorResponse.FieldViolation violation(FieldError error) {
        return new ErrorResponse.FieldViolation(error.getField(), error.getDefaultMessage());
    }
}
