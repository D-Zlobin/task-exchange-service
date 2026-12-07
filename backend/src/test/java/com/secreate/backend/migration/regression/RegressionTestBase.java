package com.secreate.backend.migration.regression;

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
 * Собственное окружение независимого регрессионного набора WP-01-10 (основная БД):
 * один разделяемый PostgreSQL 16 на Testcontainers, к которому полная цепочка
 * миграций V1–V3 применяется напрямую через Flyway API и JDBC. Spring DataSource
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

    protected static UUID insertUser(Connection c, String login, String role) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash', ?, 'Проверка регрессии', true, ?)")) {
            ps.setObject(1, id);
            ps.setObject(2, login);
            ps.setString(3, role);
            ps.setObject(4, utcNow());
            ps.executeUpdate();
        }
        return id;
    }

    protected static UUID insertTask(Connection c, UUID initiatorId, String title) throws SQLException {
        UUID businessTaskId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, 'Описание регрессионной проверки', ?)")) {
            ps.setObject(1, businessTaskId);
            ps.setObject(2, initiatorId);
            ps.setString(3, title);
            ps.setObject(4, utcNow());
            ps.executeUpdate();
        }
        return businessTaskId;
    }

    protected static UUID insertDeliveryOperation(Connection c, UUID businessTaskId, int attemptNo) throws SQLException {
        UUID operationId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, sent_at, "
                        + "request_payload, correlation_id) VALUES (?, ?, ?, 'SCHEDULER', ?, '{}'::jsonb, ?)")) {
            ps.setObject(1, operationId);
            ps.setObject(2, businessTaskId);
            ps.setObject(3, attemptNo);
            ps.setObject(4, utcNow());
            ps.setObject(5, UUID.randomUUID());
            ps.executeUpdate();
        }
        return operationId;
    }

    protected static UUID insertReconciliationRun(Connection c, String status) throws SQLException {
        UUID runId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reconciliation_runs (run_id, mode, started_at, status, cursor_before, cursor_after, "
                        + "fetched_count, inserted_count, duplicate_count, finding_count) "
                        + "VALUES (?, 'SCHEDULED', ?, ?, 0, 0, 0, 0, 0, 0)")) {
            ps.setObject(1, runId);
            ps.setObject(2, utcNow());
            ps.setString(3, status);
            ps.executeUpdate();
        }
        return runId;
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

    protected static boolean columnExists(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema = 'public' "
                        + "AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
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
