package com.secreate.backend.integration.results;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Общее окружение проверок обработчика входящих результатов WP-03-07: один
 * разделяемый PostgreSQL 16 на Testcontainers (singleton на JVM), полная
 * цепочка Flyway-миграций основной БД, сервис собирается на JdbcTemplate и
 * менеджере транзакций поверх контейнера без контекста приложения.
 */
public abstract class ResultsPostgresTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return container;
    }

    protected static DataSource dataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    protected static JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    protected static ResultProcessingService service(DataSource dataSource) {
        JdbcTemplate jdbc = jdbcTemplate(dataSource);
        return new ResultProcessingService(
                new DataSourceTransactionManager(dataSource),
                new ReceivedResultRepository(jdbc),
                new InboundErrorRecorder(jdbc),
                java.time.Clock.systemUTC());
    }

    protected static UUID insertUser(JdbcTemplate jdbc, String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', ?, true, ?)",
                id, login, "Тестовый инициатор " + login,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    /** Задание в ожидании результата — как после подтверждённого приёма доставкой. */
    protected static UUID insertTask(JdbcTemplate jdbc, UUID initiatorId, String title, String exchangeState) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, 'Описание проверочного задания', ?)",
                businessTaskId, initiatorId, title, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, ?, NULL, 1, ?)",
                businessTaskId, exchangeState, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }

    protected static String successMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                           long sequence, OffsetDateTime occurredAt) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"sum\":42},"
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    protected static String failureMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                           long sequence, OffsetDateTime occurredAt, String errorMessage) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"FAILURE\",\"errorMessage\":\"" + errorMessage + "\","
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    protected record ResultRow(long id, UUID resultId, String outcome, long receiveSequence,
                               OffsetDateTime occurredAt, OffsetDateTime receivedAt) {
    }

    protected static List<ResultRow> receivedResults(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT id, result_id, outcome, receive_sequence, occurred_at, received_at"
                        + " FROM received_results WHERE business_task_id = ? ORDER BY receive_sequence",
                (rs, rowNum) -> new ResultRow(
                        rs.getLong("id"),
                        rs.getObject("result_id", UUID.class),
                        rs.getString("outcome"),
                        rs.getLong("receive_sequence"),
                        rs.getObject("occurred_at", OffsetDateTime.class),
                        rs.getObject("received_at", OffsetDateTime.class)),
                businessTaskId);
    }

    protected record InboundErrorRow(String errorClass, String diagnostic, String sanitizedPayload,
                                     UUID businessTaskId, UUID resultId, UUID operationId,
                                     boolean authPassed, String status) {
    }

    protected static List<InboundErrorRow> inboundErrors(JdbcTemplate jdbc) {
        return jdbc.query("SELECT error_class, diagnostic, sanitized_payload::text AS sanitized,"
                        + " business_task_id, result_id, operation_id, auth_passed, status"
                        + " FROM inbound_errors ORDER BY id",
                (rs, rowNum) -> new InboundErrorRow(
                        rs.getString("error_class"),
                        rs.getString("diagnostic"),
                        rs.getString("sanitized"),
                        rs.getObject("business_task_id", UUID.class),
                        rs.getObject("result_id", UUID.class),
                        rs.getObject("operation_id", UUID.class),
                        rs.getBoolean("auth_passed"),
                        rs.getString("status")));
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }
}
