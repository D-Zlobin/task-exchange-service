package com.secreate.backend.externalservice;

import java.time.Instant;

/**
 * Ответ ошибки чтения внешнего сервиса (схема ExternalReadErrorResponse
 * OpenAPI): общий формат ErrorResponse (timestamp UTC, status, машинный
 * code, понятный message, path) плюс lastSuccessfulReadAt — время последней
 * успешной попытки чтения эмулятора в UTC (null — успешных чтений ещё не
 * было). Stack trace, сервисный токен и внутренние детали не включаются.
 */
public record ExternalReadErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        String path,
        Instant lastSuccessfulReadAt) {

    public static ExternalReadErrorResponse of(String message, String path, Instant lastSuccessfulReadAt) {
        return new ExternalReadErrorResponse(Instant.now(), 502, "EXTERNAL_READ_ERROR",
                message, path, lastSuccessfulReadAt);
    }
}
