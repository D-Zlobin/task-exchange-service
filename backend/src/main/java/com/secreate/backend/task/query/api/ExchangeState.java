package com.secreate.backend.task.query.api;

/**
 * Состояние обмена очереди (OpenAPI ExchangeState). Инициатору в реестре не
 * возвращается: поле TaskListItem.exchangeState наполняется только для роли
 * руководителя.
 */
public enum ExchangeState {

    PENDING_SEND,
    PENDING_RETRY,
    PENDING_RESULT,
    ACTION_REQUIRED,
    MANUALLY_CLOSED,
    PROCESSING_COMPLETED
}
