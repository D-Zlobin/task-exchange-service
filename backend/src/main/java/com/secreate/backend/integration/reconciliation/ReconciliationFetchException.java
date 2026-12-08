package com.secreate.backend.integration.reconciliation;

/**
 * Сбой чтения внешнего журнала результатов или нарушение протокола сверки:
 * прогон целиком откатывается и завершается статусом FAILED, курсор не
 * продвигается, следующий запуск повторяет диапазон (main-db §6.5).
 * Сообщение безопасно для журнала запусков: без токена и заголовков.
 */
public class ReconciliationFetchException extends RuntimeException {

    public ReconciliationFetchException(String message) {
        super(message);
    }
}
