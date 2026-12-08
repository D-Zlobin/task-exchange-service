package com.secreate.emulator.api;

import com.secreate.emulator.execution.UnsupportedScenarioException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;

import java.util.List;

/**
 * Ошибки внешнего контура строго по схеме ErrorResponse: повреждённое тело —
 * 400, нарушение обязательности/длин полей — 422 с fieldErrors, внутренние
 * сбои — 500 без раскрытия деталей.
 */
@RestControllerAdvice(basePackageClasses = ExternalTaskController.class)
public class ExternalApiExceptionHandler {

    @ExceptionHandler(RequestFieldValidationException.class)
    ResponseEntity<ErrorResponse> handleFieldValidation(RequestFieldValidationException exception,
                                                        ServletWebRequest request) {
        return respond(request, HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR",
                exception.getMessage(), exception.fieldErrors());
    }

    @ExceptionHandler({MalformedRequestException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ErrorResponse> handleMalformedBody(Exception exception, ServletWebRequest request) {
        return respond(request, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                "Тело запроса не соответствует схеме", null);
    }

    @ExceptionHandler(UnsupportedScenarioException.class)
    ResponseEntity<ErrorResponse> handleUnsupportedScenario(UnsupportedScenarioException exception,
                                                            ServletWebRequest request) {
        return respond(request, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Активный пресет поведения не поддержан на текущем шаге", null);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> handleUnexpected(Exception exception, ServletWebRequest request) {
        return respond(request, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Внутренняя ошибка эмулятора", null);
    }

    private ResponseEntity<ErrorResponse> respond(ServletWebRequest request, HttpStatus status, String code,
                                                  String message, List<ErrorResponse.FieldError> fieldErrors) {
        String path = request.getRequest().getRequestURI();
        ErrorResponse body = fieldErrors == null
                ? ErrorResponse.of(status.value(), code, message, path)
                : ErrorResponse.of(status.value(), code, message, path, fieldErrors);
        return ResponseEntity.status(status).body(body);
    }
}
