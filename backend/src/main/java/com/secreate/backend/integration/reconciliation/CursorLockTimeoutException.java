package com.secreate.backend.integration.reconciliation;

/**
 * Ожидание курсорной блокировки превысило ограничение ручного запуска:
 * другой запуск сверки ещё выполняется. Отображается в HTTP 409; запись
 * запуска при этом не создаётся — прогон не начинался.
 */
public class CursorLockTimeoutException extends RuntimeException {

    public CursorLockTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
