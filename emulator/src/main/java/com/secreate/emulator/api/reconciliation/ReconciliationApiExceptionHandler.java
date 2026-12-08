package com.secreate.emulator.api.reconciliation;

import com.secreate.emulator.api.ErrorResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;

/**
 * Ошибки параметров сверки по схеме ErrorResponse (400 VALIDATION_ERROR с
 * fieldErrors). Приоритет выше общего advice внешнего контура, чей обработчик
 * Exception иначе превратил бы управляемую ошибку валидации в 500.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.emulator.api.reconciliation")
public class ReconciliationApiExceptionHandler {

    @ExceptionHandler(ReconciliationRequestException.class)
    ResponseEntity<ErrorResponse> handleInvalidParameters(ReconciliationRequestException exception,
                                                          ServletWebRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        "Параметры запроса не прошли проверку",
                        request.getRequest().getRequestURI(), exception.fieldErrors()));
    }
}
