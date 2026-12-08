package com.secreate.emulator.migration.results;

import org.flywaydb.core.Flyway;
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
abstract class ResultsMigrationTestBase {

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

    protected record InsertedResult(long seq, UUID resultId) {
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
                .load();
        var result = flyway.migrate();
        if (!result.success || result.migrationsExecuted != 4) {
            throw new IllegalStateException("Ожидалось четыре успешных применения V1–V4, получено: "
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
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO external_task (business_task_id, title, description, created_at, status, temporary_failure_count)"
                        + " VALUES (?, 'Заголовок', 'Описание', now(), ?, 0) RETURNING id")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setString(2, status);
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

    protected static InsertedResult insertResult(long taskId, Long originOperationId, String source,
                                                 String outcome, String deliveryMode, String deliveryStatus,
                                                 String preset) throws SQLException {
        return insertResult(taskId, originOperationId, source, outcome, deliveryMode, deliveryStatus,
                preset, null, null, null);
    }

    protected static InsertedResult insertResult(long taskId, Long originOperationId, String source,
                                                 String outcome, String deliveryMode, String deliveryStatus,
                                                 String preset, String payload, String errorMessage,
                                                 Long createdByOwnerAccountId) throws SQLException {
        UUID resultId = UUID.randomUUID();
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,"
                        + " error_message, occurred_at, created_at, created_under_preset, delivery_mode,"
                        + " delivery_status, created_by_owner_account_id)"
                        + " VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, now(), now(), ?, ?, ?, ?)"
                        + " RETURNING seq")) {
            ps.setObject(1, resultId);
            ps.setLong(2, taskId);
            if (originOperationId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, originOperationId);
            }
            ps.setString(4, source);
            ps.setString(5, outcome);
            ps.setString(6, payload);
            ps.setString(7, errorMessage);
            ps.setString(8, preset);
            ps.setString(9, deliveryMode);
            ps.setString(10, deliveryStatus);
            if (createdByOwnerAccountId == null) {
                ps.setNull(11, java.sql.Types.BIGINT);
            } else {
                ps.setLong(11, createdByOwnerAccountId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new InsertedResult(rs.getLong(1), resultId);
            }
        }
    }

    protected static long insertDeliveryCommand(String kind, String orderedResultIdsJson,
                                                Long createdByOwnerAccountId, String preset) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO delivery_command (kind, ordered_result_ids, created_at, created_by_owner_account_id, preset_at_command)"
                        + " VALUES (?, ?::jsonb, now(), ?, ?) RETURNING id")) {
            ps.setString(1, kind);
            ps.setString(2, orderedResultIdsJson);
            if (createdByOwnerAccountId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, createdByOwnerAccountId);
            }
            ps.setString(4, preset);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertDeliveryAttempt(long commandId, int position, long resultSeq,
                                                String status) throws SQLException {
        return insertDeliveryAttempt(commandId, position, resultSeq, status, null);
    }

    protected static long insertDeliveryAttempt(long commandId, int position, long resultSeq,
                                                String status, String errorMessage) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq, status,"
                        + " started_at, error_message)"
                        + " VALUES (?, ?, ?, ?, now(), ?) RETURNING id")) {
            ps.setLong(1, commandId);
            ps.setInt(2, position);
            ps.setLong(3, resultSeq);
            ps.setString(4, status);
            ps.setString(5, errorMessage);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static void updateScenario(String preset, Long updatedByOwnerAccountId) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "UPDATE scenario_state SET active_preset = ?, updated_at = now(),"
                        + " updated_by_owner_account_id = ? WHERE id = 1")) {
            ps.setString(1, preset);
            if (updatedByOwnerAccountId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, updatedByOwnerAccountId);
            }
            ps.executeUpdate();
        }
    }

    protected static long insertIdempotencyKey(String endpoint, String key, long ownerAccountId,
                                               Long createdResultSeq, Long createdCommandId) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO idempotency_key (endpoint, key, owner_account_id, request_hash, response_snapshot,"
                        + " created_result_seq, created_command_id, created_at)"
                        + " VALUES (?, ?, ?, 'hash', '{}'::jsonb, ?, ?, now()) RETURNING id")) {
            ps.setString(1, endpoint);
            ps.setString(2, key);
            ps.setLong(3, ownerAccountId);
            if (createdResultSeq == null) {
                ps.setNull(4, java.sql.Types.BIGINT);
            } else {
                ps.setLong(4, createdResultSeq);
            }
            if (createdCommandId == null) {
                ps.setNull(5, java.sql.Types.BIGINT);
            } else {
                ps.setLong(5, createdCommandId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    protected static long insertAudit(String action, String actorKind, Long actorOwnerAccountId,
                                      String presetAtAction, String presetTo,
                                      Long resultSeq, Long deliveryCommandId) throws SQLException {
        try (PreparedStatement ps = db.connection().prepareStatement(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
                        + " preset_at_action, preset_to, result_seq, delivery_command_id)"
                        + " VALUES (now(), ?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
            ps.setString(1, action);
            ps.setString(2, actorKind);
            if (actorOwnerAccountId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, actorOwnerAccountId);
            }
            ps.setString(4, presetAtAction);
            ps.setString(5, presetTo);
            if (resultSeq == null) {
                ps.setNull(6, java.sql.Types.BIGINT);
            } else {
                ps.setLong(6, resultSeq);
            }
            if (deliveryCommandId == null) {
                ps.setNull(7, java.sql.Types.BIGINT);
            } else {
                ps.setLong(7, deliveryCommandId);
            }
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
