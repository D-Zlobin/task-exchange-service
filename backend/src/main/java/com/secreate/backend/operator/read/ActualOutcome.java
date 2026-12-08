package com.secreate.backend.operator.read;

/**
 * Фактическое исполнение задания (OpenAPI ActualOutcome): последний полученный
 * результат независимо от канала доставки.
 */
public enum ActualOutcome {

    NOT_CONFIRMED,
    SUCCESS,
    FAILURE
}
