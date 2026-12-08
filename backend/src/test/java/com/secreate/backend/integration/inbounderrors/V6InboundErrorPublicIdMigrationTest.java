package com.secreate.backend.integration.inbounderrors;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Проверка миграции V6 (WP-04-01) на реальном PostgreSQL 16: public_id
 * добавляется с заполнением существующих записей, назначается по умолчанию
 * новым записям и уникален; внутренний bigint PK и внешние ключи журналов
 * сохраняются. Каждый тест работает в собственной свежей базе данных, поэтому
 * набор повторяем без ручной очистки.
 */
class V6InboundErrorPublicIdMigrationTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    private Connection connection;
    private String databaseName;
    private String jdbcUrl;

    @BeforeEach
    void createDatabase() throws SQLException {
        databaseName = "wp0401_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }
        jdbcUrl = POSTGRES.getJdbcUrl().replaceAll("/[^/]+$", "/" + databaseName);
        connection = DriverManager.getConnection(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            connection.close();
        }
        try (Connection admin = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + databaseName + " WITH (FORCE)");
        }
    }

    private Flyway flyway(String target) {
        var configure = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            configure = configure.target(target);
        }
        return configure.load();
    }

    private long insertErrorWithoutPublicId() throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO inbound_errors (received_at, error_class, diagnostic, sanitized_payload,"
                        + " auth_passed, status) VALUES (?, 'MALFORMED_PAYLOAD', 'Повреждено до V6',"
                        + " '{}'::jsonb, true, 'OPEN') RETURNING id")) {
            ps.setObject(1, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertErrorWithDefaults() throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO inbound_errors (received_at, error_class, diagnostic, sanitized_payload,"
                        + " auth_passed, status) VALUES (?, 'MALFORMED_PAYLOAD', 'Повреждено после V6',"
                        + " '{}'::jsonb, true, 'OPEN') RETURNING id")) {
            ps.setObject(1, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private UUID publicIdOf(long id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT public_id FROM inbound_errors WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    @Test
    void v6BackfillsExistingRowsAndDefaultsNewOnes() throws SQLException {
        // Схема до V6: записи ещё не имеют public_id.
        flyway("5").migrate();
        long beforeId = insertErrorWithoutPublicId();

        flyway(null).migrate();
        UUID backfilled = publicIdOf(beforeId);
        assertThat(backfilled).isNotNull();

        long afterId = insertErrorWithDefaults();
        UUID generated = publicIdOf(afterId);
        assertThat(generated).isNotNull().isNotEqualTo(backfilled);
    }

    @Test
    void publicIdIsUniqueAndInternalBigintKeysSurvive() throws SQLException {
        flyway(null).migrate();
        long firstId = insertErrorWithDefaults();
        long secondId = insertErrorWithDefaults();
        assertThat(publicIdOf(firstId)).isNotEqualTo(publicIdOf(secondId));

        // Внутренний bigint PK остаётся целью внешних ключей журнала попыток.
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO users (id, login, password_hash, role, display_name, active, created_at)"
                        + " VALUES (?, ?, 'hash', 'OPERATOR', 'Оператор V6', true, ?)")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, "operator-v6-" + UUID.randomUUID());
            ps.setObject(3, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id,"
                        + " outcome) SELECT ?, 1, ?, id, 'FAILED' FROM users WHERE role = 'OPERATOR'"
                        + " ORDER BY created_at DESC LIMIT 1")) {
            ps.setLong(1, firstId);
            ps.setObject(2, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        // Явная вставка дубля public_id отклоняется уникальным индексом.
        UUID existing = publicIdOf(firstId);
        assertThatExceptionOfType(SQLException.class).isThrownBy(() -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO inbound_errors (public_id, received_at, error_class, diagnostic,"
                            + " sanitized_payload, auth_passed, status) VALUES (?, ?, 'MALFORMED_PAYLOAD',"
                            + " 'Дубль', '{}'::jsonb, true, 'OPEN')")) {
                ps.setObject(1, existing);
                ps.setObject(2, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
                ps.executeUpdate();
            }
        }).satisfies(e -> assertThat(e.getSQLState()).isEqualTo("23505"));
    }

    @Test
    void fullChainMigrationIsRepeatableWithV6() throws SQLException {
        flyway(null).migrate();
        insertErrorWithDefaults();
        // Повторный запуск цепочки на уже мигрированной базе не падает и не трогает данные.
        flyway(null).migrate();

        Set<UUID> ids = new HashSet<>();
        try (var statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT public_id FROM inbound_errors")) {
            while (rs.next()) {
                assertThat(rs.getObject(1, UUID.class)).isNotNull();
                ids.add(rs.getObject(1, UUID.class));
            }
        }
        assertThat(ids).hasSize(1);
    }
}
