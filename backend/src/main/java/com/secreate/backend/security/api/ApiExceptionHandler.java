package com.secreate.backend.security.api;

import com.secreate.backend.security.InvalidCredentialsException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.servlet.NoHandlerFoundException;

import java.util.List;

/**
 * Единый безопасный JSON-ответ ошибок основного API: схема ErrorResponse без
 * stack trace и секретов; диагностика внутренних сбоев остаётся в логах сервера.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ErrorResponse> validation(MethodArgumentNotValidException exception,
                                             HttpServletRequest request) {
        List<ApiFieldError> fieldErrors = exception.getBindingResult().getFieldErrors().stream()
                .map(this::toApiFieldError)
                .toList();
        return ResponseEntity.badRequest().body(ErrorResponse.withFieldErrors(
                400, "VALIDATION_ERROR", "Некорректные данные запроса", request.getRequestURI(), fieldErrors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorResponse> unreadableBody(HttpMessageNotReadableException exception,
                                                 HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ErrorResponse.of(
                400, "VALIDATION_ERROR", "Тело запроса не является корректным JSON", request.getRequestURI()));
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    ResponseEntity<ErrorResponse> invalidCredentials(InvalidCredentialsException exception,
                                                     HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ErrorResponse.of(
                401, "UNAUTHORIZED", exception.getMessage(), request.getRequestURI()));
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    ResponseEntity<ErrorResponse> notFound(Exception exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ErrorResponse.of(
                404, "NOT_FOUND", "Путь не найден", request.getRequestURI()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> internalError(Exception exception, HttpServletRequest request) {
        log.error("Внутренняя ошибка при обработке {} {}", request.getMethod(), request.getRequestURI(), exception);
        return ResponseEntity.internalServerError().body(ErrorResponse.of(
                500, "INTERNAL_ERROR", "Внутренняя ошибка сервера", request.getRequestURI()));
    }

    private ApiFieldError toApiFieldError(FieldError error) {
        return new ApiFieldError(error.getField(), error.getDefaultMessage(), error.getCode());
    }
}
