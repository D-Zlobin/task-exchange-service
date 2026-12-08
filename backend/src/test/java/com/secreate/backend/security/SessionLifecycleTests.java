package com.secreate.backend.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Жизненный цикл серверной сессии: неизвестный токен, просроченная и отозванная
 * сессии, а также неактивная учётная запись не аутентифицируют запрос (401).
 */
class SessionLifecycleTests extends SecurityTestBase {

    private final SecureRandom secureRandom = new SecureRandom();

    @Test
    void unknownTokenIsAnonymous() throws Exception {
        String token = newToken();
        mockMvc.perform(get("/api/me").cookie(sessionCookie(token)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredSessionIsAnonymous() throws Exception {
        String token = newToken();
        insertSession(token, OffsetDateTime.now().minusHours(2), OffsetDateTime.now().minusHours(1));

        mockMvc.perform(get("/api/me").cookie(sessionCookie(token)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void revokedSessionIsAnonymous() throws Exception {
        String token = login("initiator", "initiator-password");
        jdbcTemplate.update("UPDATE user_sessions SET revoked_at = now() WHERE token_hash = ?", sha256(token));

        mockMvc.perform(get("/api/me").cookie(sessionCookie(token)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void inactiveUserSessionIsAnonymous() throws Exception {
        String token = login("operator", "operator-password");
        try {
            jdbcTemplate.update("UPDATE users SET active = false WHERE login = 'operator'");
            mockMvc.perform(get("/api/me").cookie(sessionCookie(token)))
                    .andExpect(status().isUnauthorized());
        } finally {
            jdbcTemplate.update("UPDATE users SET active = true WHERE login = 'operator'");
        }
    }

    private void insertSession(String token, OffsetDateTime createdAt, OffsetDateTime expiresAt) {
        UUID userId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE login = 'initiator'", UUID.class);
        jdbcTemplate.update("""
                        INSERT INTO user_sessions (id, token_hash, user_id, created_at, expires_at, last_seen_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """,
                UUID.randomUUID(), sha256(token), userId, createdAt, expiresAt, createdAt);
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String sha256(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }
}
