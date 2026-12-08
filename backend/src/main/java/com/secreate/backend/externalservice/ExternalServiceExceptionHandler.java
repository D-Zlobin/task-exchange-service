package com.secreate.backend.externalservice;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Ошибка чтения внешнего сервиса по схеме ExternalReadErrorResponse:
 * 502 EXTERNAL_READ_ERROR с временем последней успешной попытки чтения.
 * Приоритет выше общего ApiExceptionHandler, чей обработчик Exception иначе
 * превратил бы управляемую ошибку чтения в 500 INTERNAL_ERROR.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.backend.externalservice")
public class ExternalServiceExceptionHandler {

    @ExceptionHandler(ExternalReadException.class)
    ResponseEntity<ExternalReadErrorResponse> externalReadError(ExternalReadException exception,
                                                                HttpServletRequest request) {
        return ResponseEntity.status(502).body(ExternalReadErrorResponse.of(
                exception.getMessage(), request.getRequestURI(), exception.lastSuccessfulReadAt()));
    }
}
