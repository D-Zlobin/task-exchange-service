package com.secreate.emulator.management.auth;

/**
 * Учётная запись владельца консоли из собственной БД эмулятора.
 */
public record OwnerAccount(Long id, String login, String passwordHash, String displayName, boolean active) {
}
