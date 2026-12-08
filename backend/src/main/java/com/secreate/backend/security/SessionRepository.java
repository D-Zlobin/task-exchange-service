package com.secreate.backend.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к серверным сессиям (таблица user_sessions, main-db §3.2): создание,
 * отзыв по выходу/смене токена, поиск действующей сессии по хэшу токена cookie
 * и очистка просроченных записей.
 */
@Repository
class SessionRepository {

    private final JdbcTemplate jdbcTemplate;

    SessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Действующая сессия по хэшу токена: не отозвана, не просрочена, владелец активен.
     */
    Optional<ActiveSession> findActiveByTokenHash(String tokenHash) {
        List<ActiveSession> found = jdbcTemplate.query(
                """
                        SELECT s.id AS session_id, s.expires_at, s.last_seen_at,
                               u.id AS user_id, u.login, u.display_name, u.role
                        FROM user_sessions s
                        JOIN users u ON u.id = s.user_id
                        WHERE s.token_hash = ?
                          AND s.revoked_at IS NULL
                          AND s.expires_at > now()
                          AND u.active
                        """,
                (rs, rowNum) -> new ActiveSession(
                        rs.getObject("session_id", UUID.class),
                        rs.getObject("user_id", UUID.class),
                        rs.getString("login"),
                        rs.getString("display_name"),
                        Role.valueOf(rs.getString("role")),
                        rs.getObject("expires_at", OffsetDateTime.class),
                        rs.getObject("last_seen_at", OffsetDateTime.class)),
                tokenHash);
        return found.stream().findFirst();
    }

    void insert(UUID sessionId, String tokenHash, UUID userId,
                OffsetDateTime createdAt, OffsetDateTime expiresAt) {
        jdbcTemplate.update(
                """
                        INSERT INTO user_sessions (id, token_hash, user_id, created_at, expires_at, last_seen_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                sessionId, tokenHash, userId, createdAt, expiresAt, createdAt);
    }

    boolean revokeById(UUID sessionId, OffsetDateTime revokedAt) {
        return jdbcTemplate.update(
                """
                        UPDATE user_sessions
                        SET revoked_at = ?
                        WHERE id = ? AND revoked_at IS NULL
                        """,
                revokedAt, sessionId) > 0;
    }

    boolean revokeByTokenHash(String tokenHash, OffsetDateTime revokedAt) {
        return jdbcTemplate.update(
                """
                        UPDATE user_sessions
                        SET revoked_at = ?
                        WHERE token_hash = ? AND revoked_at IS NULL
                        """,
                revokedAt, tokenHash) > 0;
    }

    void touchLastSeen(UUID sessionId, OffsetDateTime lastSeenAt) {
        jdbcTemplate.update("UPDATE user_sessions SET last_seen_at = ? WHERE id = ?", lastSeenAt, sessionId);
    }

    int deleteExpired(OffsetDateTime now) {
        return jdbcTemplate.update("DELETE FROM user_sessions WHERE expires_at <= ?", now);
    }

    record ActiveSession(
            UUID sessionId,
            UUID userId,
            String login,
            String displayName,
            Role role,
            OffsetDateTime expiresAt,
            OffsetDateTime lastSeenAt) {
    }
}
