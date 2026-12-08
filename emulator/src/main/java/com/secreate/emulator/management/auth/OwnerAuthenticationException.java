package com.secreate.emulator.management.auth;

import org.springframework.security.core.AuthenticationException;

/**
 * Неверные данные входа владельца. Приводит к одинаковому ответу 401
 * независимо от того, какая часть учётных данных неверна.
 */
public class OwnerAuthenticationException extends AuthenticationException {

    public OwnerAuthenticationException() {
        super(OwnerAuthenticationService.BAD_CREDENTIALS_MESSAGE);
    }
}
