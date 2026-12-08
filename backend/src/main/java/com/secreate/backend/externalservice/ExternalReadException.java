package com.secreate.backend.externalservice;

import java.time.Instant;

/**
 * Явная ошибка чтения внешнего сервиса: эмулятор недоступен, отклонил
 * сервисную аутентификацию, ответил временной ошибкой или вернул ответ в
 * неожиданном формате. Несёт безопасное сообщение без секретов и время
 * последней успешной попытки чтения (null — успешных чтений ещё не было).
 * Устаревшие данные вместо ошибки не возвращаются.
 */
public class ExternalReadException extends RuntimeException {

    private final Instant lastSuccessfulReadAt;

    public ExternalReadException(String message, Instant lastSuccessfulReadAt) {
        super(message);
        this.lastSuccessfulReadAt = lastSuccessfulReadAt;
    }

    public Instant lastSuccessfulReadAt() {
        return lastSuccessfulReadAt;
    }
}
