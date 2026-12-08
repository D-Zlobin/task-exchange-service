package com.secreate.emulator.management.read;

import com.secreate.emulator.management.auth.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;

/**
 * JSON-представления ошибок read-only контура консоли (контракт ErrorResponse)
 * без stack trace и внутренних деталей: 400 для невалидных параметров,
 * 404 для отсутствующего внешнего задания.
 */
@RestControllerAdvice(basePackages = "com.secreate.emulator.management.read")
public class ManagementReadApiExceptionHandler {

    @ExceptionHandler(ReadRequestException.class)
    public ResponseEntity<ErrorResponse> invalidRequest(ReadRequestException exception,
                                                        HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Параметры запроса не прошли проверку", exception.fieldErrors()));
    }

    @ExceptionHandler(TaskNotFoundException.class)
    public ResponseEntity<ErrorResponse> taskNotFound(TaskNotFoundException exception,
                                                      HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorResponse.of(request, HttpStatus.NOT_FOUND.value(), "NOT_FOUND",
                        exception.getMessage()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> typeMismatch(MethodArgumentTypeMismatchException exception,
                                                      HttpServletRequest request) {
        List<ErrorResponse.FieldViolation> violations = List.of(
                new ErrorResponse.FieldViolation(exception.getName(), "Значение параметра некорректно"));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Параметры запроса не прошли проверку", violations));
    }
}
