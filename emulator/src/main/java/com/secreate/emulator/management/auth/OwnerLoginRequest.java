package com.secreate.emulator.management.auth;

import jakarta.validation.constraints.NotBlank;

/**
 * Тело входа владельца в независимую консоль (контракт OwnerLoginRequest).
 */
public record OwnerLoginRequest(
        @NotBlank(message = "Логин обязателен") String login,
        @NotBlank(message = "Пароль обязателен") String password) {
}
