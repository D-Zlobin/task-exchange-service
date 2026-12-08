package com.secreate.backend.security;

import java.security.Principal;
import java.util.UUID;

/**
 * Аутентифицированный владелец серверной сессии: principal контекста безопасности.
 * Данные получены из действующей записи user_sessions с соединением users, поэтому
 * роль нельзя подменить параметром запроса или выбором на клиенте.
 */
public record AuthenticatedUser(
        UUID userId,
        String login,
        String displayName,
        Role role,
        UUID sessionId) implements Principal {

    @Override
    public String getName() {
        return login;
    }
}
