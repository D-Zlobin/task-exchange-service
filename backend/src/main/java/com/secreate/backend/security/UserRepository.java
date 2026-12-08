package com.secreate.backend.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к учётным записям внутренних ролей (таблица users, main-db §3.1).
 */
@Repository
class UserRepository {

    private final JdbcTemplate jdbcTemplate;

    UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    Optional<UserRecord> findByLogin(String login) {
        List<UserRecord> found = jdbcTemplate.query(
                """
                        SELECT id, login, password_hash, role, display_name, active
                        FROM users
                        WHERE login = ?
                        """,
                (rs, rowNum) -> new UserRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("login"),
                        rs.getString("password_hash"),
                        Role.valueOf(rs.getString("role")),
                        rs.getString("display_name"),
                        rs.getBoolean("active")),
                login);
        return found.stream().findFirst();
    }

    void updateLastLoginAt(UUID userId, OffsetDateTime lastLoginAt) {
        jdbcTemplate.update("UPDATE users SET last_login_at = ? WHERE id = ?", lastLoginAt, userId);
    }

    record UserRecord(
            UUID id,
            String login,
            String passwordHash,
            Role role,
            String displayName,
            boolean active) {
    }
}
