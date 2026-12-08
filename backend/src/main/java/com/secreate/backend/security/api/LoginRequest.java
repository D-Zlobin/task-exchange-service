package com.secreate.backend.security.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Тело входа (схема LoginRequest OpenAPI).
 */
public record LoginRequest(

        @NotBlank(message = "Логин обязателен")
        @Size(max = 64, message = "Логин не должен быть длиннее 64 символов")
        String login,

        @NotBlank(message = "Пароль обязателен")
        @Size(max = 128, message = "Пароль не должен быть длиннее 128 символов")
        String password) {
}
