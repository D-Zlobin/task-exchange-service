package com.secreate.emulator.faults;

import com.secreate.emulator.api.ErrorResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;

/**
 * HTTP-представления сбоев пресетов внешнего приёма: временная ошибка 503
 * (UNAVAILABLE, THREE_TEMPORARY_FAILURES) и постоянный отказ 422
 * (PERMANENT_CONTENT_REJECTION) строго по схеме ErrorResponse внешнего контура,
 * без stack trace и внутренних деталей. Журнальные записи операций уже
 * зафиксированы транзакцией приёма до возникновения исключений.
 *
 * @Order HIGHEST_PRECEDENCE: общий обработчик внешнего контура объявляет
 * generic-обработчик Exception, а советы с исключениями перебираются по
 * порядку — без явного приоритета отказ пресета уходил бы в общий 500.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.secreate.emulator.api")
public class PresetFaultExceptionHandler {

    @ExceptionHandler(TemporaryServiceUnavailableException.class)
    ResponseEntity<ErrorResponse> handleTemporary(TemporaryServiceUnavailableException exception,
                                                  ServletWebRequest request) {
        return respond(request, HttpStatus.SERVICE_UNAVAILABLE, "TEMPORARILY_UNAVAILABLE",
                "Внешний сервис временно недоступен, повторите попытку позже");
    }

    @ExceptionHandler(PermanentContentRejectedException.class)
    ResponseEntity<ErrorResponse> handlePermanent(PermanentContentRejectedException exception,
                                                  ServletWebRequest request) {
        return respond(request, HttpStatus.UNPROCESSABLE_ENTITY, "PERMANENT_CONTENT_REJECTION",
                exception.getMessage());
    }

    private ResponseEntity<ErrorResponse> respond(ServletWebRequest request, HttpStatus status, String code,
                                                  String message) {
        String path = request.getRequest().getRequestURI();
        return ResponseEntity.status(status).body(ErrorResponse.of(status.value(), code, message, path));
    }
}
