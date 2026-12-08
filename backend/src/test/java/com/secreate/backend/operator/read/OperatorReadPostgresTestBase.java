package com.secreate.backend.operator.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Общее окружение проверок read API оператора WP-03-11: один разделяемый
 * PostgreSQL 16 на Testcontainers (singleton на JVM), полная цепочка
 * Flyway-миграций основной БД, read API собирается на JdbcTemplate поверх
 * контейнера без контекста приложения. Факты состояния (очередь, операции,
 * результаты, ручное закрытие) готовятся прямыми INSERT/UPDATE — read API
 * обязан корректно проецировать сохранённые данные.
 */
public abstract class OperatorReadPostgresTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static final AtomicLong EXTERNAL_SEQ = new AtomicLong(System.currentTimeMillis());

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

    protected static OperatorTaskReadService readService(DataSource dataSource) {
        return new OperatorTaskReadService(new OperatorTaskReadRepository(jdbcTemplate(dataSource)));
    }

    protected static MockMvc readMvc(OperatorTaskReadService service) {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new OperatorTaskReadController(service))
                .setMessageConverters(
                        new StringHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    protected static UUID insertUser(JdbcTemplate jdbc, String login, Role role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', ?, ?, true, ?)",
                id, login, role.name(), "Тестовый пользователь " + login,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    protected static AuthenticatedUser principal(UUID userId, String login, Role role) {
        return new AuthenticatedUser(userId, login, "Тестовый пользователь " + login, role, UUID.randomUUID());
    }

    /** Задание с записью очереди PENDING_SEND, как после атомарного создания. */
    protected static UUID insertTask(JdbcTemplate jdbc, UUID initiatorId, String title, String description) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                businessTaskId, initiatorId, title, description, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_SEND', NULL, 0, ?)",
                businessTaskId, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }

    protected static UUID insertCorrectedCopy(JdbcTemplate jdbc, UUID initiatorId, String title,
                                              UUID originTaskId) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description,"
                        + " origin_business_task_id, created_at) VALUES (?, ?, ?, 'Исправленная копия', ?, ?)",
                businessTaskId, initiatorId, title, originTaskId, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_SEND', NULL, 0, ?)",
                businessTaskId, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }

    protected static void updateQueue(JdbcTemplate jdbc, UUID businessTaskId, String exchangeState,
                                      String lastErrorClass, int attemptCount, OffsetDateTime nextAttemptAt) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = ?, last_error_class = ?, attempt_count = ?,"
                        + " next_attempt_at = ?, updated_at = ? WHERE business_task_id = ?",
                exchangeState, lastErrorClass, attemptCount,
                nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt.toInstant()),
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()), businessTaskId);
    }

    protected static void confirmAcceptance(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime acceptedAt) {
        jdbc.update("UPDATE tasks SET accepted_at = ? WHERE business_task_id = ?",
                Timestamp.from(acceptedAt.toInstant()), businessTaskId);
    }

    protected static void setCreatedAt(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime createdAt) {
        jdbc.update("UPDATE tasks SET created_at = ? WHERE business_task_id = ?",
                Timestamp.from(createdAt.toInstant()), businessTaskId);
    }

    /** Полная журнальная запись физической отправки с итогом (или без — в полёте). */
    protected static UUID insertDeliveryOperation(JdbcTemplate jdbc, UUID businessTaskId, int attemptNo,
                                                  String trigger, UUID operatorId, OffsetDateTime sentAt,
                                                  String requestJson, String responseStatus, String responseJson,
                                                  String errorClass, String errorDetail, Long durationMs,
                                                  UUID correlationId) {
        UUID operationId = UUID.randomUUID();
        jdbc.update("INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger,"
                        + " operator_id, sent_at, request_payload, response_status, response_payload,"
                        + " error_class, error_detail, duration_ms, correlation_id)"
                        + " VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, CAST(? AS jsonb), ?, ?, ?, ?)",
                operationId, businessTaskId, attemptNo, trigger, operatorId,
                Timestamp.from(sentAt.toInstant()), requestJson, responseStatus, responseJson,
                errorClass, errorDetail, durationMs, correlationId);
        return operationId;
    }

    protected record StoredResult(long id, long receiveSequence) {
    }

    /**
     * Фактическое получение результата отдельной записью журнала; указатель
     * актуальности не трогается — это делает {@link #makeActual}.
     */
    protected static StoredResult receiveResult(JdbcTemplate jdbc, UUID businessTaskId, UUID resultId,
                                                UUID operationId, String origin, String outcome,
                                                String payloadJson, String errorMessage,
                                                OffsetDateTime occurredAt, OffsetDateTime receivedAt,
                                                String source, UUID reconciliationRunId) {
        long externalSeq = EXTERNAL_SEQ.incrementAndGet();
        var keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin,"
                            + " external_seq, outcome, payload, error_message, occurred_at, received_at, source,"
                            + " reconciliation_run_id)"
                            + " VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?)",
                    new String[]{"id", "receive_sequence"});
            ps.setObject(1, resultId);
            ps.setObject(2, businessTaskId);
            ps.setObject(3, operationId);
            ps.setString(4, origin);
            ps.setLong(5, externalSeq);
            ps.setString(6, outcome);
            ps.setString(7, payloadJson);
            ps.setString(8, errorMessage);
            ps.setObject(9, Timestamp.from(occurredAt.toInstant()));
            ps.setObject(10, Timestamp.from(receivedAt.toInstant()));
            ps.setString(11, source);
            ps.setObject(12, reconciliationRunId);
            return ps;
        }, keyHolder);
        var keys = keyHolder.getKeyList().get(0);
        return new StoredResult(((Number) keys.get("id")).longValue(),
                ((Number) keys.get("receive_sequence")).longValue());
    }

    /** Указатель актуального результата, как после обработки callback/сверки. */
    protected static void makeActual(JdbcTemplate jdbc, UUID businessTaskId, long receivedResultId) {
        jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?",
                receivedResultId, businessTaskId);
    }

    protected static UUID insertReconciliationRun(JdbcTemplate jdbc, UUID operatorId) {
        UUID runId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO reconciliation_runs (run_id, mode, operator_id, started_at, finished_at,"
                        + " status, cursor_before, cursor_after, new_cursor, fetched_count, inserted_count,"
                        + " duplicate_count, finding_count)"
                        + " VALUES (?, ?, ?, ?, ?, 'COMPLETED', 0, 0, 0, 0, 0, 0, 0)",
                runId, operatorId == null ? "SCHEDULED" : "MANUAL", operatorId,
                Timestamp.from(now.toInstant()), Timestamp.from(now.toInstant()));
        return runId;
    }

    protected static void insertManualClose(JdbcTemplate jdbc, UUID businessTaskId, UUID operatorId,
                                            String reason, OffsetDateTime closedAt) {
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, ?, lower(?), ?, ?)",
                businessTaskId, reason, reason, operatorId, Timestamp.from(closedAt.toInstant()));
    }

    protected static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }
}
