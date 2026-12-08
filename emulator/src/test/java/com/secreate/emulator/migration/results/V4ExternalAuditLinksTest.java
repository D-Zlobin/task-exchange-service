package com.secreate.emulator.migration.results;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-04-05 миграции V4 (ссылки внешнего аудита для
 * RESULT_DELIVERED): обновление базы с записями, созданными до V4, не
 * переписывает прошлый аудит (ссылки задним числом не выдумываются), а все
 * новые записи обязаны содержать ссылки на результат и команду доставки;
 * инварианты остальных действий сохраняются. Каждый тест получает собственную
 * свежую базу данных.
 */
@Testcontainers
class V4ExternalAuditLinksTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    private String databaseName;
    private String jdbcUrl;
    private Connection connection;

    @BeforeEach
    void createDatabase() throws SQLException {
        databaseName = "v4_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + databaseName);
        }
        jdbcUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + databaseName;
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

    @Test
    void upgradeKeepsLegacyDeliveredRowsUntouchedAndChecksNewRows() throws Exception {
        Flyway upToV3 = flyway(MigrationVersion.fromVersion("3"));
        var beforeUpgrade = upToV3.migrate();
        assertThat(beforeUpgrade.success).isTrue();
        assertThat(beforeUpgrade.migrationsExecuted).isEqualTo(3);

        long ownerId = insertOwnerAccount("legacy-owner");
        long taskId = insertTask();
        long resultSeq = insertResult(taskId);
        long manualCommandId = insertCommand("MANUAL", ownerId);
        // Записи аудита, созданные до V4: RESULT_DELIVERED без ссылок (связь в details).
        insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "UNAVAILABLE", null, null);
        insertAudit("RESULTS_RELEASED", "USER", ownerId, "UNAVAILABLE", null, null, manualCommandId);
        insertAudit("RESULT_DELIVERED", "SYSTEM", null, "UNAVAILABLE", null, null, null,
                "{\"resultSeq\":" + resultSeq + "}");

        var upgrade = flyway(null).migrate();
        assertThat(upgrade.success).isTrue();
        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(flyway(null).validateWithResult().validationSuccessful).isTrue();

        // Прошлый аудит не переписан: ссылки legacy-записи остались пустыми.
        try (var statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT actor_kind, preset_at_action, result_seq, delivery_command_id, details::text"
                             + " FROM external_audit WHERE action = 'RESULT_DELIVERED'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("SYSTEM");
            assertThat(rs.getString(2)).isEqualTo("UNAVAILABLE");
            assertThat(rs.getObject(3)).isNull();
            assertThat(rs.getObject(4)).isNull();
            assertThat(rs.getString(5)).contains("\"resultSeq\": " + resultSeq);
            assertThat(rs.next()).isFalse();
        }

        // Новые записи RESULT_DELIVERED обязаны содержать обе ссылки.
        long automaticCommandId = insertCommand("AUTOMATIC", null);
        assertSqlState("23514",
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, null, automaticCommandId));
        assertSqlState("23514",
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, resultSeq, null));
        insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, resultSeq, automaticCommandId);

        // Инварианты остальных действий не изменились.
        assertSqlState("23514",
                () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "NORMAL", resultSeq, null));
        assertSqlState("23514",
                () -> insertAudit("RESULTS_RELEASED", "USER", ownerId, "NORMAL", null, resultSeq, manualCommandId));
        assertSqlState("23514",
                () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId, "NORMAL", null, null, null));
        assertSqlState("23514",
                () -> insertAudit("RESULT_DELIVERED", "USER", ownerId, "NORMAL", null, resultSeq, automaticCommandId));
    }

    @Test
    void freshChainAcceptsLinkedDeliveryAuditAndKeepsChecks() throws Exception {
        var result = flyway(null).migrate();
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(4);

        long ownerId = insertOwnerAccount("fresh-owner");
        long taskId = insertTask();
        long resultSeq = insertResult(taskId);
        long automaticCommandId = insertCommand("AUTOMATIC", null);

        insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, resultSeq, automaticCommandId);
        try (var statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT result_seq, delivery_command_id FROM external_audit"
                             + " WHERE action = 'RESULT_DELIVERED'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).isEqualTo(resultSeq);
            assertThat(rs.getLong(2)).isEqualTo(automaticCommandId);
        }

        assertSqlState("23503",
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, 999_999L, automaticCommandId));
        assertSqlState("23503",
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, resultSeq, 999_999L));
    }

    // --- инфраструктура и helpers ---

    private Flyway flyway(MigrationVersion target) {
        var configuration = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private long insertOwnerAccount(String login) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO owner_account (login, password_hash, display_name, active, created_at)"
                        + " VALUES (?, 'hash', 'Владелец', true, now()) RETURNING id")) {
            ps.setString(1, login);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertTask() throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO external_task (business_task_id, title, description, created_at, status,"
                        + " temporary_failure_count)"
                        + " VALUES (?, 'Заголовок', 'Описание', now(), 'EXECUTION_SUCCEEDED', 0) RETURNING id")) {
            ps.setObject(1, UUID.randomUUID());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertResult(long taskId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,"
                        + " error_message, occurred_at, created_at, created_under_preset, delivery_mode,"
                        + " delivery_status)"
                        + " VALUES (?, ?, NULL, 'EXECUTION', 'SUCCESS', '{}'::jsonb, NULL, now(), now(), 'NORMAL',"
                        + " 'AUTOMATIC', 'DELIVERED') RETURNING seq")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setLong(2, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long insertCommand(String kind, Long ownerId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_command (kind, ordered_result_ids, created_at, created_by_owner_account_id,"
                        + " preset_at_command) VALUES (?, '[]'::jsonb, now(), ?, 'NORMAL') RETURNING id")) {
            ps.setString(1, kind);
            if (ownerId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, ownerId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void insertAudit(String action, String actorKind, Long ownerId, String presetAtAction, String presetTo,
                             Long resultSeq, Long commandId) throws SQLException {
        insertAudit(action, actorKind, ownerId, presetAtAction, presetTo, resultSeq, commandId, null);
    }

    private void insertAudit(String action, String actorKind, Long ownerId, String presetAtAction, String presetTo,
                             Long resultSeq, Long commandId, String detailsJson) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,"
                        + " preset_at_action, preset_to, result_seq, delivery_command_id, details)"
                        + " VALUES (now(), ?, ?, ?, ?, ?, ?, ?, ?::jsonb)")) {
            ps.setString(1, action);
            ps.setString(2, actorKind);
            if (ownerId == null) {
                ps.setNull(3, java.sql.Types.BIGINT);
            } else {
                ps.setLong(3, ownerId);
            }
            ps.setString(4, presetAtAction);
            ps.setString(5, presetTo);
            if (resultSeq == null) {
                ps.setNull(6, java.sql.Types.BIGINT);
            } else {
                ps.setLong(6, resultSeq);
            }
            if (commandId == null) {
                ps.setNull(7, java.sql.Types.BIGINT);
            } else {
                ps.setLong(7, commandId);
            }
            if (detailsJson == null) {
                ps.setNull(8, java.sql.Types.VARCHAR);
            } else {
                ps.setString(8, detailsJson);
            }
            ps.executeUpdate();
        }
    }

    private static void assertSqlState(String expectedSqlState, SqlCall call) {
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

    @FunctionalInterface
    private interface SqlCall {
        void run() throws SQLException;
    }
}
