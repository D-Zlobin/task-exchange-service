package com.secreate.backend.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.report.ActualSuccessQuery;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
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
 * Общее окружение проверок сводной панели WP-04-03: один разделяемый
 * PostgreSQL 16 на Testcontainers (singleton на JVM), полная цепочка
 * Flyway-миграций основной БД, панель собирается на JdbcTemplate поверх
 * контейнера без контекста приложения. Факты состояния (очередь, результаты,
 * ручное закрытие) готовятся прямыми INSERT/UPDATE. Показатель фактического
 * успеха подменяется контролируемой реализацией ActualSuccessQuery с той же
 * семантикой, что закреплена координатором (актуальный результат по
 * tasks.latest_received_result_id); интеграционную связь с реализацией
 * WP-04-02 проверяет координатор.
 */
public abstract class DashboardPostgresTestBase {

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

    /**
     * Контролируемая реализация общего контракта для изолированных тестов:
     * число заданий, чей актуальный полученный результат (указатель
     * tasks.latest_received_result_id) имеет исход SUCCESS.
     */
    protected static ActualSuccessQuery jdbcActualSuccessQuery(JdbcTemplate jdbc) {
        return () -> {
            Long value = jdbc.queryForObject(
                    "SELECT count(*) FROM tasks t"
                            + " JOIN received_results lr ON lr.id = t.latest_received_result_id"
                            + " WHERE lr.outcome = 'SUCCESS'", Long.class);
            return value == null ? 0 : value;
        };
    }

    /** ObjectProvider с реальной семантикой Spring: без бина getIfAvailable() даёт null. */
    protected static ObjectProvider<ActualSuccessQuery> providerOf(ActualSuccessQuery query) {
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        if (query != null) {
            beanFactory.registerSingleton("actualSuccessQuery", query);
        }
        return beanFactory.getBeanProvider(ActualSuccessQuery.class);
    }

    protected static DashboardService dashboardService(DataSource dataSource, ActualSuccessQuery query) {
        return new DashboardService(new DashboardRepository(jdbcTemplate(dataSource)), providerOf(query));
    }

    protected static MockMvc dashboardMvc(DashboardService service) {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new DashboardController(service))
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
