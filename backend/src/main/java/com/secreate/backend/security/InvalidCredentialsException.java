package com.secreate.backend.security;

/**
 * Неверные учётные данные входа: единая 401 для неизвестного логина,
 * несовпадения пароля и неактивной учётной записи.
 */
public class InvalidCredentialsException extends RuntimeException {

    InvalidCredentialsException() {
        super("Неверный логин или пароль");
    }
}
