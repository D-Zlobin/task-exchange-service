package com.secreate.backend.security;

/**
 * Внутренняя роль пользователя основного приложения (контракт Role OpenAPI;
 * значения совпадают с CHECK-ограничением users.role основной БД).
 */
public enum Role {

    INITIATOR,
    OPERATOR,
    MANAGER
}
