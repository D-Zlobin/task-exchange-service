package com.secreate.emulator.migration.regression;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Собственное окружение независимого регрессионного набора WP-01-10 (БД эмулятора):
 * один разделяемый PostgreSQL 16 на Testcontainers, к которому полная цепочка
 * миграций V1–V4 применяется напрямую через Flyway API и JDBC. Spring DataSource
 * и контекст приложения не используются; прежние migration test base не наследуются.
 *
 * Каждый тест получает собственную свежую базу данных (создаётся до теста,
 * удаляется после), поэтому повторный запуск набора не требует ручной очистки,
 * тесты внутри класса и сами классы не влияют друг на друга.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class RegressionTestBase {

    static final String SQLSTATE_CHECK_VIOLATION = "23514";
    static final String SQLSTATE_UNIQUE_VIOLATION = "23505";
    static final String SQLSTATE_FOREIGN_KEY_VIOLATION = "23503";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    protected Connection connection;
    protected Flyway flyway;
    private String databaseName;

    @BeforeEach
    void createDatabase() throws SQLException {
        databaseName = "regression_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }
        String jdbcUrl = POSTGRES.getJdbcUrl().replaceAll("/[^/]+$", "/" + databaseName);
        flyway = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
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

    /** Применяет полную цепочку к свежей БД и возвращает результат первого migrate. */
    protected MigrateResult migrateFullChain() {
        MigrateResult result = flyway.migrate();
        assertThat(result.success).isTrue();
        return result;
    }

    protected static void expectSqlState(String expectedSqlState, ThrowingSql runnable) {
        assertThatExceptionOfType(SQLException.class)
                .isThrownBy(runnable::run)
                .satisfies(e -> assertThat(e.getSQLState())
                        .as("SQLState of %s", e.getMessage())
                        .isEqualTo(expectedSqlState));
    }

    @FunctionalInterface
    protected interface ThrowingSql {
        void run() throws Exception;
    }

    protected static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    protected static long insertOwnerAccount(Connection c, String login) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO owner_account (login, password_hash, display_name, active, created_at) "
                        + "VALUES (?, 'hash', 'Владелец', true, now()) RETURNING id")) {
            ps.setString(1, login);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertExternalTask(Connection c, UUID businessTaskId, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO external_task (business_task_id, title, description, created_at, status, "
                        + "temporary_failure_count) VALUES (?, 'Заголовок', 'Описание', now(), ?, 0) RETURNING id")) {
            ps.setObject(1, businessTaskId);
            ps.setString(2, status);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertIncomingOperation(Connection c, long taskId, UUID operationId, String outcome)
            throws SQLException {
        return insertIncomingOperation(c, taskId, operationId, outcome, null);
    }

    protected static long insertIncomingOperation(Connection c, long taskId, UUID operationId, String outcome,
                                                  String errorCode) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, error_code, active_preset) "
                        + "VALUES (?, ?, now(), ?, ?, 'NORMAL') RETURNING id")) {
            ps.setObject(1, operationId);
            ps.setLong(2, taskId);
            ps.setString(3, outcome);
            ps.setString(4, errorCode);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertExecution(Connection c, long taskId, long triggerOperationId, String outcome)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome, "
                        + "failure_reason) VALUES (?, ?, now(), now(), ?, ?) RETURNING id")) {
            ps.setLong(1, taskId);
            ps.setLong(2, triggerOperationId);
            ps.setString(3, outcome);
            ps.setString(4, "SUCCESS".equals(outcome) ? null : "ошибка исполнения");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    protected static boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    protected static boolean indexExists(Connection c, String table, String index) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM pg_indexes WHERE schemaname = 'public' AND tablename = ? AND indexname = ?")) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    protected static String indexDefinition(Connection c, String table, String index) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = ? AND indexname = ?")) {
            ps.setString(1, table);
            ps.setString(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("index %s on %s", index, table).isTrue();
                return rs.getString(1);
            }
        }
    }

    protected static long countRows(Connection c, String table) throws SQLException {
        try (var statement = c.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
