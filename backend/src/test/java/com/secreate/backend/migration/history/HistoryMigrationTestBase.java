package com.secreate.backend.migration.history;

import org.flywaydb.core.Flyway;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Общее окружение миграционных проверок WP-01-04: один разделяемый PostgreSQL 16
 * на Testcontainers, к которому миграции основной БД применяются напрямую через
 * Flyway API и JDBC. Spring DataSource и контекст приложения не используются.
 * База независима от migration/core/: старый base ориентирован только на V1,
 * здесь применяется вся цепочка classpath:db/migration (V1…V4).
 */
abstract class HistoryMigrationTestBase {

    static final String SQLSTATE_CHECK_VIOLATION = "23514";
    static final String SQLSTATE_UNIQUE_VIOLATION = "23505";
    static final String SQLSTATE_FOREIGN_KEY_VIOLATION = "23503";
    static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
        flyway().migrate();
    }

    static Flyway flyway() {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
    }

    static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    static void expectSqlState(String expectedSqlState, ThrowingSql runnable) {
        assertThatExceptionOfType(SQLException.class)
                .isThrownBy(runnable::run)
                .satisfies(e -> assertThat(e.getSQLState())
                        .as("SQLState of %s", e.getMessage())
                        .isEqualTo(expectedSqlState));
    }

    @FunctionalInterface
    interface ThrowingSql {
        void run() throws SQLException;
    }

    static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    static UUID insertUser(Connection c, String login, String role) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash', ?, 'Проверка', true, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, login);
            ps.setString(3, role);
            ps.setObject(4, utcNow());
            ps.executeUpdate();
        }
        return id;
    }

    static UUID insertTask(Connection c, UUID initiatorId, String title) throws SQLException {
        UUID businessTaskId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, 'Описание задания для проверок миграции', ?)")) {
            ps.setObject(1, businessTaskId);
            ps.setObject(2, initiatorId);
            ps.setString(3, title);
            ps.setObject(4, utcNow());
            ps.executeUpdate();
        }
        return businessTaskId;
    }

    static long insertInboundError(Connection c, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO inbound_errors (received_at, error_class, diagnostic, sanitized_payload, auth_passed, status) "
                        + "VALUES (?, 'MALFORMED_PAYLOAD', 'диагностика без секретов', ?::jsonb, true, ?) "
                        + "RETURNING id")) {
            ps.setObject(1, utcNow());
            ps.setString(2, "{\"businessTaskId\":null}");
            ps.setString(3, status);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    static long countRows(Connection c, String table, String whereClause, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + table + " " + whereClause)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    static boolean indexExists(Connection c, String table, String index) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM pg_indexes WHERE schemaname = 'public' AND tablename = ? AND indexname = ?")) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static void execute(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
