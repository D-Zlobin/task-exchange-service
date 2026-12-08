package com.secreate.backend.operator.actions;

import com.secreate.backend.integration.delivery.DeliveryProcessor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Общее окружение проверок ручных действий оператора WP-03-10: один
 * разделяемый PostgreSQL 16 на Testcontainers с полной цепочкой Flyway
 * (включая V5 с сохранённым ручным триггером), сервис собирается на
 * JdbcTemplate и менеджере транзакций без контекста приложения.
 */
public abstract class OperatorActionsTestDatabase {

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

    protected static OperatorTaskActionService service(DataSource dataSource, java.time.Clock clock) {
        return new OperatorTaskActionService(
                new DataSourceTransactionManager(dataSource),
                new OperatorTaskActionRepository(jdbc(dataSource)),
                org.mockito.Mockito.mock(DeliveryProcessor.class),
                clock);
    }

    protected static UUID insertUser(JdbcTemplate jdbc, String login, String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', ?, ?, true, ?)",
                id, login, role, "Тест " + role + " " + login, Timestamp.from(Instant.now()));
        return id;
    }

    /** Атомарная пара tasks + delivery_queue, как при создании задания API. */
    protected static UUID insertTaskWithQueue(JdbcTemplate jdbc, UUID initiatorId, String exchangeState,
                                              int attemptCount, OffsetDateTime nextAttemptAt) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime createdAt = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, 'Описание проверочного задания', ?)",
                businessTaskId, initiatorId, "Задание " + businessTaskId, Timestamp.from(createdAt.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, ?, ?, ?, ?)",
                businessTaskId, exchangeState, nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt.toInstant()),
                attemptCount, Timestamp.from(createdAt.toInstant()));
        return businessTaskId;
    }

    /**
     * Актуальный фактический результат задания: запись получения и указатель
     * tasks.latest_received_result_id, как после обработки callback.
     */
    protected static void insertActualResult(JdbcTemplate jdbc, UUID businessTaskId, String outcome) {
        String payloadJson = "SUCCESS".equals(outcome) ? "{\"processed\":true}" : null;
        String errorMessage = "SUCCESS".equals(outcome) ? null : "Ошибка исполнения задания";
        Long id = jdbc.queryForObject(
                "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin, "
                        + "external_seq, outcome, payload, error_message, occurred_at, received_at, source) "
                        + "VALUES (?, ?, NULL, 'EXECUTION', ?, ?, CAST(? AS jsonb), ?, now(), now(), 'CALLBACK') "
                        + "RETURNING id",
                Long.class,
                UUID.randomUUID(), businessTaskId, Math.abs(UUID.randomUUID().getLeastSignificantBits() % 100000),
                outcome, payloadJson, errorMessage);
        jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?",
                id, businessTaskId);
    }

    protected record QueueRow(String exchangeState, int attemptCount, OffsetDateTime nextAttemptAt,
                              String pendingTrigger, UUID pendingOperatorId) {
    }

    protected static QueueRow queueRow(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT exchange_state, attempt_count, next_attempt_at, pending_trigger, pending_operator_id "
                        + "FROM delivery_queue WHERE business_task_id = ?",
                (rs, rowNum) -> new QueueRow(rs.getString("exchange_state"), rs.getInt("attempt_count"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class),
                        rs.getString("pending_trigger"),
                        rs.getObject("pending_operator_id", UUID.class)),
                businessTaskId);
    }

    protected record ActionKeyRow(String action, String idempotencyKey, String requestHash, String resultRef) {
    }

    protected static List<ActionKeyRow> actionKeys(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT action, idempotency_key, request_hash, result_ref::text FROM action_keys "
                        + "WHERE subject_task_id = ? ORDER BY id",
                (rs, rowNum) -> new ActionKeyRow(rs.getString("action"), rs.getString("idempotency_key"),
                        rs.getString("request_hash"), rs.getString("result_ref")),
                businessTaskId);
    }

    protected record ClosureRow(String reason, String reasonNorm, UUID closedBy, OffsetDateTime closedAt) {
    }

    protected static ClosureRow closureRow(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT reason, reason_norm, closed_by, closed_at FROM manual_closures "
                        + "WHERE business_task_id = ?",
                rs -> rs.next()
                        ? new ClosureRow(rs.getString("reason"), rs.getString("reason_norm"),
                        rs.getObject("closed_by", UUID.class), rs.getObject("closed_at", OffsetDateTime.class))
                        : null,
                businessTaskId);
    }

    protected record HistoryRow(String eventType, String actorKind, UUID actorId, String reason) {
    }

    protected static List<HistoryRow> history(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT event_type, actor_kind, actor_id, reason FROM task_history "
                        + "WHERE business_task_id = ? ORDER BY id",
                (rs, rowNum) -> new HistoryRow(rs.getString("event_type"), rs.getString("actor_kind"),
                        rs.getObject("actor_id", UUID.class), rs.getString("reason")),
                businessTaskId);
    }

    protected static List<String> historyEventTypes(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    protected static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Управляемые часы: instant подвигается вручную, зона всегда UTC. */
    protected static final class TestClock extends java.time.Clock {
        private Instant instant;

        TestClock(Instant instant) {
            this.instant = instant;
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

    /** Изоляция между тестами на разделяемом контейнере. */
    @BeforeEach
    void cleanSharedDatabase() {
        jdbc(dataSource()).update("TRUNCATE tasks, users CASCADE");
    }
}
