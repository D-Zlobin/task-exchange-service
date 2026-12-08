package com.secreate.backend.integration.delivery;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Общее окружение проверок исходящей доставки: один разделяемый PostgreSQL 16
 * на Testcontainers с применённой цепочкой Flyway-миграций основной БД.
 * Компоненты собираются на JdbcTemplate и менеджере транзакций без контекста
 * приложения; подтверждение приёма проверяется существующим
 * TaskDetailsAssembler (пользовательская проекция DONE).
 */
public abstract class DeliveryTestDatabase {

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

    protected static JdbcTemplate jdbc(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    protected static DeliveryProcessor processor(DataSource dataSource, String emulatorBaseUrl,
                                                 java.time.Clock clock, int batchSize) {
        return processor(dataSource, emulatorBaseUrl, clock,
                Duration.ofSeconds(2), Duration.ofSeconds(30), 0.0, new Random(1), batchSize);
    }

    protected static DeliveryProcessor processor(DataSource dataSource, String emulatorBaseUrl,
                                                 java.time.Clock clock, Duration baseDelay, Duration maxDelay,
                                                 double jitter, Random random, int batchSize) {
        JdbcTemplate jdbc = jdbc(dataSource);
        EmulatorDeliveryClient client = new EmulatorDeliveryClient(
                emulatorBaseUrl, "test-service-token",
                Duration.ofMillis(500), Duration.ofMillis(300));
        DeliveryBackoffPolicy backoff = new DeliveryBackoffPolicy(baseDelay, maxDelay, jitter, random);
        return new DeliveryProcessor(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource),
                new DeliveryQueueRepository(jdbc), client, backoff, clock, batchSize);
    }

    protected static UUID insertInitiator(JdbcTemplate jdbc, String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', ?, true, ?)",
                id, login, "Инициатор " + login, Timestamp.from(Instant.now()));
        return id;
    }

    /** Атомарная пара tasks + delivery_queue, как при создании задания API. */
    protected static UUID insertTaskWithQueue(JdbcTemplate jdbc, UUID initiatorId, String title,
                                              String description, OffsetDateTime createdAt) {
        UUID businessTaskId = UUID.randomUUID();
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                businessTaskId, initiatorId, title, description, Timestamp.from(createdAt.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, 'PENDING_SEND', NULL, 0, ?)",
                businessTaskId, Timestamp.from(createdAt.toInstant()));
        return businessTaskId;
    }

    public record QueueRow(String exchangeState, Integer attemptCount, OffsetDateTime nextAttemptAt,
                           String lastErrorClass, OffsetDateTime lastErrorAt) {
    }

    protected static QueueRow queueRow(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT exchange_state, attempt_count, next_attempt_at, last_error_class, last_error_at "
                        + "FROM delivery_queue WHERE business_task_id = ?",
                (rs, rowNum) -> new QueueRow(rs.getString("exchange_state"), rs.getInt("attempt_count"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class),
                        rs.getString("last_error_class"), rs.getObject("last_error_at", OffsetDateTime.class)),
                businessTaskId);
    }

    public record OperationRow(UUID operationId, UUID correlationId, int attemptNo, String responseStatus,
                               String responsePayload, String errorClass, String errorDetail,
                               Long durationMs, String requestPayload) {
    }

    protected static List<OperationRow> operations(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query(
                "SELECT operation_id, correlation_id, attempt_no, response_status, response_payload::text, "
                        + "error_class, error_detail, duration_ms, request_payload::text "
                        + "FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                (rs, rowNum) -> {
                    long duration = rs.getLong("duration_ms");
                    boolean durationIsNull = rs.wasNull();
                    return new OperationRow(
                            rs.getObject("operation_id", UUID.class),
                            rs.getObject("correlation_id", UUID.class),
                            rs.getInt("attempt_no"),
                            rs.getString("response_status"),
                            rs.getString("response_payload"),
                            rs.getString("error_class"),
                            rs.getString("error_detail"),
                            durationIsNull ? null : duration,
                            rs.getString("request_payload"));
                },
                businessTaskId);
    }

    protected static List<String> historyEventTypes(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    protected static OffsetDateTime acceptedAt(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT accepted_at FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? rs.getObject("accepted_at", OffsetDateTime.class) : null, businessTaskId);
    }

    /** Управляемые часы: instant подвигается вручную, зона всегда UTC. */
    protected static final class TestClock extends java.time.Clock {
        private Instant instant;

        TestClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }

    /**
     * Изоляция между тестами на разделяемом контейнере: очередь, журналы и
     * задания обнуляются, чтобы тик планировщика видел только записки теста.
     */
    @org.junit.jupiter.api.BeforeEach
    void cleanSharedDatabase() {
        jdbc(dataSource()).update("TRUNCATE tasks, users CASCADE");
    }
}
