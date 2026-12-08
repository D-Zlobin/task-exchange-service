package com.secreate.backend.task.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.command.persistence.TaskCommandRepository;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import com.secreate.backend.task.query.api.TaskQueryController;
import com.secreate.backend.task.query.domain.TaskQueryService;
import com.secreate.backend.task.query.persistence.TaskQueryRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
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
 * Общее окружение query-проверок WP-02-08: один разделяемый PostgreSQL 16 на
 * Testcontainers (singleton на JVM), полная цепочка Flyway-миграций основной
 * БД, read API собирается на JdbcTemplate поверх контейнера без контекста
 * приложения. Задания создаются реальным command-сервисом (WP-02-02), затем
 * факты состояния (приём, результаты, очередь, ручное закрытие) доводятся
 * прямыми INSERT/UPDATE — read API обязан корректно проецировать сохранённые
 * факты.
 */
public abstract class TaskQueryPostgresTestBase {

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

    protected static TaskCommandService commandService(DataSource dataSource) {
        JdbcTemplate jdbc = jdbcTemplate(dataSource);
        return new TaskCommandService(
                new DataSourceTransactionManager(dataSource),
                new TaskCommandRepository(jdbc),
                new TaskDetailsAssembler(jdbc));
    }

    protected static TaskQueryService queryService(DataSource dataSource) {
        return new TaskQueryService(new TaskQueryRepository(jdbcTemplate(dataSource)));
    }

    protected static MockMvc queryMvc(TaskQueryService service) {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new TaskQueryController(service))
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

    protected static UUID createTask(TaskCommandService service, String login, String title, String description) {
        var result = service.createOrReplay(login, "query-key-" + UUID.randomUUID(),
                new TaskCreateRequest(title, description, null, null));
        return result.details().businessTaskId();
    }

    protected static UUID createCorrectedCopy(TaskCommandService service, String login,
                                              String title, String description, UUID originTaskId) {
        var result = service.createOrReplay(login, "query-key-" + UUID.randomUUID(),
                new TaskCreateRequest(title, description, null, originTaskId));
        return result.details().businessTaskId();
    }

    protected static void setQueueState(JdbcTemplate jdbc, UUID businessTaskId, String exchangeState,
                                        String lastErrorClass) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = ?, last_error_class = ?, updated_at = ?"
                        + " WHERE business_task_id = ?",
                exchangeState, lastErrorClass,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()), businessTaskId);
    }

    protected static void confirmAcceptance(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime acceptedAt) {
        jdbc.update("UPDATE tasks SET accepted_at = ? WHERE business_task_id = ?",
                Timestamp.from(acceptedAt.toInstant()), businessTaskId);
    }

    /**
     * Сохраняет входящий результат и делает его актуальным для задания,
     * как это делает callback/сверка (domain §2.3, §3.3).
     */
    protected static long receiveResult(JdbcTemplate jdbc, UUID businessTaskId, String outcome,
                                        String payloadJson, String errorMessage, OffsetDateTime occurredAt) {
        long externalSeq = EXTERNAL_SEQ.incrementAndGet();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq,"
                            + " outcome, payload, error_message, occurred_at, received_at, source)"
                            + " VALUES (?, ?, 'EXECUTION', ?, ?, CAST(? AS jsonb), ?, ?, ?, 'CALLBACK')",
                    new String[]{"id"});
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, businessTaskId);
            ps.setLong(3, externalSeq);
            ps.setString(4, outcome);
            ps.setString(5, payloadJson);
            ps.setString(6, errorMessage);
            ps.setObject(7, Timestamp.from(occurredAt.toInstant()));
            ps.setObject(8, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
            return ps;
        }, keyHolder);
        long receivedResultId = keyHolder.getKey().longValue();
        jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?",
                receivedResultId, businessTaskId);
        return receivedResultId;
    }

    protected static void insertHistoryEvent(JdbcTemplate jdbc, UUID businessTaskId, String eventType,
                                             OffsetDateTime occurredAt, UUID actorId, String actorKind,
                                             String reason, UUID operationId, Long receivedResultId,
                                             String detailJson) {
        jdbc.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind,"
                        + " actor_id, reason, operation_id, received_result_id, detail)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))",
                businessTaskId, eventType, Timestamp.from(occurredAt.toInstant()), actorKind, actorId,
                reason, operationId, receivedResultId, detailJson);
    }

    protected static void insertManualClose(JdbcTemplate jdbc, UUID businessTaskId, UUID operatorId,
                                            String reason, OffsetDateTime closedAt) {
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, ?, lower(?), ?, ?)",
                businessTaskId, reason, reason, operatorId, Timestamp.from(closedAt.toInstant()));
    }

    protected static void setCreatedAt(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime createdAt) {
        jdbc.update("UPDATE tasks SET created_at = ? WHERE business_task_id = ?",
                Timestamp.from(createdAt.toInstant()), businessTaskId);
    }

    protected static UUID insertDeliveryOperation(JdbcTemplate jdbc, UUID businessTaskId, int attemptNo,
                                                  OffsetDateTime sentAt) {
        UUID operationId = UUID.randomUUID();
        jdbc.update("INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger,"
                        + " operator_id, sent_at, request_payload, correlation_id)"
                        + " VALUES (?, ?, ?, 'SCHEDULER', NULL, ?, '{}'::jsonb, ?)",
                operationId, businessTaskId, attemptNo, Timestamp.from(sentAt.toInstant()), UUID.randomUUID());
        return operationId;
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
