package com.secreate.backend.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.report.persistence.ExecutionReportRepository;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Общее окружение проверок отчёта фактического успеха WP-04-02: один
 * разделяемый PostgreSQL 16 на Testcontainers (singleton на JVM), полная
 * цепочка Flyway-миграций основной БД, отчёт собирается на JdbcTemplate
 * поверх контейнера без контекста приложения. Факты состояния (приём,
 * результаты, указатель актуальности, ручное закрытие) готовятся прямыми
 * INSERT/UPDATE — отчёт обязан корректно проецировать сохранённые данные и
 * не выдумывать записи.
 */
public abstract class ExecutionReportPostgresTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static final AtomicLong EXTERNAL_SEQ = new AtomicLong(System.currentTimeMillis());
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());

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

    protected static ExecutionReportService reportService(DataSource dataSource) {
        return new ExecutionReportService(new ExecutionReportRepository(new JdbcTemplate(dataSource)));
    }

    protected static MockMvc reportMvc(ExecutionReportService service) {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new ExecutionReportController(service))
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

    protected static void setCreatedAt(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime createdAt) {
        jdbc.update("UPDATE tasks SET created_at = ? WHERE business_task_id = ?",
                Timestamp.from(createdAt.toInstant()), businessTaskId);
    }

    /** Подтверждение приёма внешним сервисом без фактического результата. */
    protected static void confirmAcceptance(JdbcTemplate jdbc, UUID businessTaskId, OffsetDateTime acceptedAt) {
        jdbc.update("UPDATE tasks SET accepted_at = ? WHERE business_task_id = ?",
                Timestamp.from(acceptedAt.toInstant()), businessTaskId);
    }

    protected record StoredResult(long id, long receiveSequence) {
    }

    /**
     * Фактическое получение результата отдельной записью журнала; указатель
     * актуальности не трогается — это делает {@link #makeActual}.
     */
    protected static StoredResult receiveResult(JdbcTemplate jdbc, UUID businessTaskId, UUID resultId,
                                                String outcome, OffsetDateTime occurredAt,
                                                OffsetDateTime receivedAt) {
        boolean success = "SUCCESS".equals(outcome);
        long externalSeq = EXTERNAL_SEQ.incrementAndGet();
        var keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin,"
                            + " external_seq, outcome, payload, error_message, occurred_at, received_at, source,"
                            + " reconciliation_run_id)"
                            + " VALUES (?, ?, NULL, 'EXECUTION', ?, ?, CAST(? AS jsonb), ?, ?, ?, 'CALLBACK', NULL)",
                    new String[]{"id", "receive_sequence"});
            ps.setObject(1, resultId);
            ps.setObject(2, businessTaskId);
            ps.setLong(3, externalSeq);
            ps.setString(4, outcome);
            ps.setString(5, success ? "{\"note\": \"выполнено\"}" : null);
            ps.setString(6, success ? null : "Внешняя система не смогла выполнить задание");
            ps.setObject(7, Timestamp.from(occurredAt.toInstant()));
            ps.setObject(8, Timestamp.from(receivedAt.toInstant()));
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

    /** Успешный результат, сразу ставший актуальным. */
    protected static StoredResult receiveActualSuccess(JdbcTemplate jdbc, UUID businessTaskId,
                                                       OffsetDateTime occurredAt, OffsetDateTime receivedAt) {
        StoredResult stored = receiveResult(jdbc, businessTaskId, UUID.randomUUID(), "SUCCESS",
                occurredAt, receivedAt);
        makeActual(jdbc, businessTaskId, stored.id());
        return stored;
    }

    protected static void insertManualClose(JdbcTemplate jdbc, UUID businessTaskId, UUID operatorId,
                                            String reason, OffsetDateTime closedAt) {
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, ?, lower(?), ?, ?)",
                businessTaskId, reason, reason, operatorId, Timestamp.from(closedAt.toInstant()));
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'MANUALLY_CLOSED', next_attempt_at = NULL,"
                + " updated_at = ? WHERE business_task_id = ?", Timestamp.from(closedAt.toInstant()), businessTaskId);
    }

    protected static OffsetDateTime utcNow() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    /** Секундная точность для стабильного сравнения сериализованных времён. */
    protected static OffsetDateTime seconds(OffsetDateTime value) {
        return value.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    }

    protected static JsonNode performJson(MockMvc mvc, AuthenticatedUser caller,
                                          org.springframework.util.MultiValueMap<String, String> params)
            throws Exception {
        var request = get("/api/reports/executions").principal(caller);
        if (params != null) {
            request = request.params(params);
        }
        MvcResult result = mvc.perform(request).andReturn();
        if (result.getResponse().getStatus() != 200) {
            throw new AssertionError("Ожидался 200, получен " + result.getResponse().getStatus()
                    + ": " + result.getResponse().getContentAsString());
        }
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    /** Идентификаторы заданий страницы отчёта в порядке ответа. */
    protected static List<String> reportIds(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("content").forEach(item -> ids.add(item.get("businessTaskId").asText()));
        return ids;
    }

    protected static String performCsv(MockMvc mvc, AuthenticatedUser caller,
                                       org.springframework.util.MultiValueMap<String, String> params)
            throws Exception {
        var request = get("/api/reports/executions.csv").principal(caller);
        if (params != null) {
            request = request.params(params);
        }
        MvcResult result = mvc.perform(request).andReturn();
        if (result.getResponse().getStatus() != 200) {
            throw new AssertionError("Ожидался 200, получен " + result.getResponse().getStatus()
                    + ": " + result.getResponse().getContentAsString());
        }
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }
}
