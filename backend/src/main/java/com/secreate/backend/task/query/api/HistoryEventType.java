package com.secreate.backend.task.query.api;

/**
 * Тип значимого события пользовательской истории (OpenAPI HistoryEventType).
 * Проекция внутренних типов task_history: внутренние события очереди и retry
 * без API-эквивалента (QUEUED, OPERATION_SENT, TEMPORARY_FAILURE,
 * ERROR_RESOLVED) не проецируются ни для одной роли, RETRY_REQUESTED
 * (MANUAL_RETRY) скрывается от инициатора.
 */
public enum HistoryEventType {

    TASK_CREATED,
    CORRECTED_COPY_CREATED,
    ACCEPTANCE_CONFIRMED,
    RESULT_RECEIVED,
    EXECUTION_ERROR,
    CONTENT_ERROR,
    MANUAL_RETRY,
    MANUAL_CLOSE
}
