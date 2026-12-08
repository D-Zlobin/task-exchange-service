package com.secreate.emulator.management.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;

/**
 * JSON-представления ошибок управляющего контура консоли (ErrorResponse)
 * без stack trace и внутренних деталей.
 */
@RestControllerAdvice(basePackages = "com.secreate.emulator.management")
public class ManagementApiExceptionHandler {

    @ExceptionHandler(OwnerAuthenticationException.class)
    public ResponseEntity<ErrorResponse> badCredentials(OwnerAuthenticationException exception,
                                                        HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ErrorResponse.of(request, HttpStatus.UNAUTHORIZED.value(), "UNAUTHORIZED",
                        exception.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> validation(MethodArgumentNotValidException exception,
                                                    HttpServletRequest request) {
        List<ErrorResponse.FieldViolation> violations = exception.getBindingResult()
                .getFieldErrors().stream()
                .map(error -> new ErrorResponse.FieldViolation(
                        error.getField(), error.getDefaultMessage()))
                .toList();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Поля запроса не прошли проверку", violations));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> unreadableBody(HttpMessageNotReadableException exception,
                                                        HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Тело запроса не является корректным JSON"));
    }
}
