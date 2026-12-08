package com.secreate.emulator.management.scenario;

import com.secreate.emulator.management.auth.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Ошибки разбора SetScenarioRequest: 400 по схеме ErrorResponse управляющего
 * контура консоли без stack trace и внутренних деталей. Повреждённый JSON
 * (HttpMessageNotReadableException) уже обрабатывается общим advice
 * management-пакета, здесь — только семантические нарушения схемы.
 */
@RestControllerAdvice(basePackages = "com.secreate.emulator.management.scenario")
public class ScenarioExceptionHandler {

    @ExceptionHandler(InvalidScenarioRequestException.class)
    public ResponseEntity<ErrorResponse> invalidRequest(InvalidScenarioRequestException exception,
                                                        HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(request, HttpStatus.BAD_REQUEST.value(), "VALIDATION_ERROR",
                        exception.getMessage()));
    }
}
