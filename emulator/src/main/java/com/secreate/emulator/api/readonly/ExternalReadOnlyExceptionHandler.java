package com.secreate.emulator.api.readonly;

import com.secreate.emulator.api.ErrorResponse;
import com.secreate.emulator.management.read.ReadRequestException;
import com.secreate.emulator.management.read.TaskNotFoundException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;

/**
 * Ошибки технического read-only контура по схеме ErrorResponse: 400
 * VALIDATION_ERROR с fieldErrors для невалидных параметров, 404 NOT_FOUND для
 * неизвестного businessTaskId. Приоритет выше общего advice внешнего контура,
 * чей обработчик Exception иначе превратил бы управляемую ошибку валидации
 * или отсутствие задания в 500.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.emulator.api.readonly")
public class ExternalReadOnlyExceptionHandler {

    @ExceptionHandler(ReadRequestException.class)
    ResponseEntity<ErrorResponse> invalidRequest(ReadRequestException exception, ServletWebRequest request) {
        List<ErrorResponse.FieldError> fieldErrors = exception.fieldErrors().stream()
                .map(violation -> new ErrorResponse.FieldError(violation.field(), violation.message()))
                .toList();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Параметры запроса не прошли проверку",
                        request.getRequest().getRequestURI(), fieldErrors));
    }

    @ExceptionHandler(TaskNotFoundException.class)
    ResponseEntity<ErrorResponse> taskNotFound(TaskNotFoundException exception, ServletWebRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorResponse.of(HttpStatus.NOT_FOUND.value(), "NOT_FOUND",
                        exception.getMessage(), request.getRequest().getRequestURI()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorResponse> typeMismatch(MethodArgumentTypeMismatchException exception,
                                               ServletWebRequest request) {
        List<ErrorResponse.FieldError> fieldErrors = List.of(
                new ErrorResponse.FieldError(exception.getName(), "Значение параметра некорректно"));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Параметры запроса не прошли проверку",
                        request.getRequest().getRequestURI(), fieldErrors));
    }
}
