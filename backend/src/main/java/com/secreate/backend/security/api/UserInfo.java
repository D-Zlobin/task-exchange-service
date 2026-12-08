package com.secreate.backend.security.api;

import com.secreate.backend.security.Role;

/**
 * Текущий пользователь (схема UserInfo OpenAPI: login, displayName, role).
 */
public record UserInfo(String login, String displayName, Role role) {
}
