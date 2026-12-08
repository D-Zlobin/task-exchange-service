package com.secreate.backend.operator.read;

/**
 * Класс последней ошибки обмена (OpenAPI ErrorClass): временная ошибка
 * доставки либо постоянная ошибка содержимого.
 */
public enum ErrorClass {

    TEMPORARY,
    PERMANENT_CONTENT
}
