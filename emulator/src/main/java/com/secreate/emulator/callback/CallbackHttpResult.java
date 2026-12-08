package com.secreate.emulator.callback;

import java.time.OffsetDateTime;

/**
 * Исход одной физической HTTP-отправки callback: либо успешный ответ основного
 * backend (2xx), либо зафиксированная ошибка (статус ответа или недоступность).
 */
public record CallbackHttpResult(
        boolean success,
        Integer httpStatus,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        String errorMessage) {

    static CallbackHttpResult success(int httpStatus, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
        return new CallbackHttpResult(true, httpStatus, startedAt, finishedAt, null);
    }

    static CallbackHttpResult failure(Integer httpStatus, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                                      String errorMessage) {
        String message = errorMessage == null || errorMessage.isBlank() ? "Доставка не выполнена" : errorMessage;
        String compact = message.length() <= 1000 ? message : message.substring(0, 1000);
        return new CallbackHttpResult(false, httpStatus, startedAt, finishedAt, compact);
    }
}
