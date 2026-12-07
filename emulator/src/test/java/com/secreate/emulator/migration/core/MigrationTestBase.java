package com.secreate.emulator.migration.core;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

@Testcontainers
abstract class MigrationTestBase {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    protected static MigratedDatabase db;

    @FunctionalInterface
    protected interface SqlCall {
        void run() throws SQLException;
    }

    protected record MigratedDatabase(Flyway flyway, Connection connection) implements AutoCloseable {
        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }

    @BeforeEach
    void migrateFreshDatabase() throws SQLException {
        db = freshMigratedDatabase();
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        db.close();
    }

    private static MigratedDatabase freshMigratedDatabase() throws SQLException {
        String database = "mig_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        String jdbcUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + database;
        Flyway flyway = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target("1")
                .load();
        MigrateResult result = flyway.migrate();
        if (!result.success || result.migrationsExecuted != 1) {
            throw new IllegalStateException("Ожидалось одно успешное применение V1, получено: "
                    + result.migrationsExecuted);
        }
        return new MigratedDatabase(flyway, DriverManager.getConnection(
                jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    protected static long insertOwnerAccount(String login) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO owner_account (login, password_hash, display_name, active, created_at)"
                        + " VALUES (?, 'hash', 'Владелец', true, now()) RETURNING id")) {
            ps.setString(1, login);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertTask(String status) throws SQLException {
        return insertTask(UUID.randomUUID(), "Заголовок", "Описание", status, 0);
    }

    protected static long insertTask(UUID businessTaskId, String title, String description,
                                     String status, int temporaryFailureCount) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO external_task (business_task_id, title, description, created_at, status, temporary_failure_count)"
                        + " VALUES (?, ?, ?, now(), ?, ?) RETURNING id")) {
            ps.setObject(1, businessTaskId);
            ps.setString(2, title);
            ps.setString(3, description);
            ps.setString(4, status);
            ps.setInt(5, temporaryFailureCount);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertOperation(long taskId, UUID operationId, String outcome,
                                          String errorCode, String preset) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, error_code, active_preset)"
                        + " VALUES (?, ?, now(), ?, ?, ?) RETURNING id")) {
            ps.setObject(1, operationId);
            ps.setLong(2, taskId);
            ps.setString(3, outcome);
            ps.setString(4, errorCode);
            ps.setString(5, preset);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertExecution(long taskId, long triggerOperationId,
                                          String outcome, String failureReason) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome, failure_reason)"
                        + " VALUES (?, ?, now(), now(), ?, ?) RETURNING id")) {
            ps.setLong(1, taskId);
            ps.setLong(2, triggerOperationId);
            ps.setString(3, outcome);
            ps.setString(4, failureReason);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static void assertSqlState(String expectedSqlState, SqlCall call) {
        try {
            call.run();
        } catch (SQLException e) {
            if (expectedSqlState.equals(e.getSQLState())) {
                return;
            }
            throw new AssertionError("Ожидался SQLState " + expectedSqlState
                    + ", получен " + e.getSQLState() + ": " + e.getMessage(), e);
        }
        throw new AssertionError("Ожидалось SQLException с SQLState " + expectedSqlState + ", но запрос прошёл");
    }

    protected static long countRows(String table) throws SQLException {
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
