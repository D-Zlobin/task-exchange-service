package com.secreate.backend.integration.inbounderrors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.integration.results.InboundErrorRecorder;
import com.secreate.backend.integration.results.ReceivedResultRepository;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Общее окружение проверок жизненного цикла входящих ошибок WP-04-01: один
 * разделяемый PostgreSQL 16 на Testcontainers (singleton на JVM), полная
 * цепочка Flyway-миграций основной БД (включая V6 с public_id), сервис и
 * контроллер собираются на JdbcTemplate поверх контейнера без контекста
 * приложения (standalone MockMvc), поэтому набор не занимает сетевых портов
 * приложения и не конфликтует с параллельными агентами. Обработка сообщений
 * идёт через реальный ResultProcessingService (WP-03-07).
 */
public abstract class InboundErrorsPostgresTestBase {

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

    /** Сервис с реальным общим обработчиком результатов поверх контейнера. */
    protected static InboundErrorService service(DataSource dataSource) {
        return service(dataSource, null);
    }

    /**
     * Сервис с подменённым обработчиком результатов (для сценариев временного
     * сбоя); null — реальный ResultProcessingService.
     */
    protected static InboundErrorService service(DataSource dataSource, ResultProcessingService override) {
        JdbcTemplate jdbc = jdbcTemplate(dataSource);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        ResultProcessingService processing = override != null ? override : new ResultProcessingService(
                transactionManager,
                new ReceivedResultRepository(jdbc),
                new InboundErrorRecorder(jdbc),
                Clock.systemUTC());
        return new InboundErrorService(transactionManager,
                new InboundErrorRepository(jdbc), processing, Clock.systemUTC());
    }

    protected static MockMvc mvc(InboundErrorService service) {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new InboundErrorsController(service))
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

    /** Запись реестра, как её создаёт InboundErrorRecorder при приёме callback. */
    protected static UUID insertInboundError(JdbcTemplate jdbc, String errorClass, String diagnostic,
                                             String sanitizedPayload, boolean authPassed,
                                             UUID businessTaskId, UUID operationId, UUID resultId,
                                             OffsetDateTime receivedAt) {
        UUID publicId = UUID.randomUUID();
        var keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO inbound_errors (public_id, received_at, business_task_id, operation_id,"
                            + " result_id, error_class, diagnostic, sanitized_payload, auth_passed, status)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, 'OPEN')",
                    new String[]{"id"});
            ps.setObject(1, publicId);
            ps.setObject(2, Timestamp.from(receivedAt.toInstant()));
            ps.setObject(3, businessTaskId);
            ps.setObject(4, operationId);
            ps.setObject(5, resultId);
            ps.setString(6, errorClass);
            ps.setString(7, diagnostic);
            ps.setString(8, sanitizedPayload);
            ps.setBoolean(9, authPassed);
            return ps;
        }, keyHolder);
        return publicId;
    }

    protected static String successMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                           long sequence, OffsetDateTime occurredAt) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"sum\":42},"
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    protected static long countRows(JdbcTemplate jdbc, String sql, Object... args) {
        Long count = jdbc.queryForObject(sql, Long.class, args);
        return count == null ? 0 : count;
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
