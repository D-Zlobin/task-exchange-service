package com.secreate.backend.regression.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Общее окружение консолидированного API-набора WP-06-02: один разделяемый
 * PostgreSQL 16 на Testcontainers (singleton на JVM), приложение поднимается
 * конкретными классами набора через {@code @SpringBootTest} с полной цепочкой
 * миграций V1–V7 (включая демонстрационных пользователей V4 и нагрузочных V7), реальной
 * серверной цепочкой безопасности и реальными планировщиками; HTTP идёт через
 * MockMvc, исходящие вызовы — к подменному эмулятору по реальному HTTP.
 * Изоляция между тестами — перечистка бизнес-таблиц, ручная очистка не нужна.
 * Классы с собственным порядком очистки (восстановление после перезапуска)
 * переопределяют {@link #cleanBusinessTables()}.
 */
public abstract class RegressionApiTestBase {

    static final String SESSION_COOKIE = "SECREATE_SESSION";

    /** Сервисный токен внешнего контура: и доставка, и callback используют его. */
    static final String SERVICE_TOKEN = "s06-wp06-02-service-token";

    /** Планировщики доставки и сверки заглушены длинным initial-delay. */
    static final String[] SCHEDULERS_IDLE = {
            "secreate.delivery.scheduler-initial-delay=PT10M",
            "secreate.delivery.scheduler-delay=PT10M",
            "secreate.reconciliation.scheduler-initial-delay=PT10M",
            "secreate.reconciliation.scheduler-delay=PT10M",
            "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
            "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
    };

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }

    /** Изоляция между тестами: демонстрационные пользователи V4 сохраняются. */
    @BeforeEach
    void cleanBusinessTables() {
        jdbcTemplate.update("TRUNCATE TABLE tasks, creation_keys, delivery_queue, delivery_operations,"
                + " received_results, manual_closures, action_keys, task_history,"
                + " inbound_errors, inbound_error_attempts, reconciliation_runs, reconciliation_findings CASCADE");
        jdbcTemplate.update("DELETE FROM reconciliation_cursor");
    }

    // ------------------------------------------------------------------
    // HTTP-хелперы
    // ------------------------------------------------------------------

    /** Выполняет вход демонстрационным пользователем и возвращает токен сессии. */
    protected String login(String login, String password) throws Exception {
        var response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie).startsWith(SESSION_COOKIE + "=");
        return setCookie.split(";", 2)[0].substring((SESSION_COOKIE + "=").length());
    }

    protected Cookie session(String token) {
        return new Cookie(SESSION_COOKIE, token);
    }

    /** Создаёт задание инициатором по HTTP; возвращает businessTaskId ответа. */
    protected UUID createTask(String initiatorSession, String title, String idempotencyKey) throws Exception {
        String body = mockMvc.perform(post("/api/tasks")
                        .cookie(session(initiatorSession))
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\",\"description\":\"Описание набора WP-06-02\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(objectMapper.readTree(body).get("businessTaskId").asText());
    }

    /** Технический callback эмулятора с сервисным токеном. */
    protected ResultActions callback(String rawBody) throws Exception {
        return mockMvc.perform(post("/api/integration/results")
                .header("X-Service-Token", SERVICE_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(rawBody));
    }

    protected ResultActions callbackWithToken(String token, String rawBody) throws Exception {
        var request = post("/api/integration/results").contentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            request = request.header("X-Service-Token", token);
        }
        return mockMvc.perform(request.content(rawBody));
    }

    /** GET /api/tasks/{id} инициатором: карточка с актуальным фактом. */
    protected JsonNode initiatorTask(String initiatorSession, UUID businessTaskId) throws Exception {
        String body = mockMvc.perform(get("/api/tasks/{id}", businessTaskId)
                        .cookie(session(initiatorSession)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    protected JsonNode managerReport(String managerSession) throws Exception {
        String body = mockMvc.perform(get("/api/reports/executions").cookie(session(managerSession)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    protected JsonNode managerDashboard(String managerSession) throws Exception {
        String body = mockMvc.perform(get("/api/dashboard").cookie(session(managerSession)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    // ------------------------------------------------------------------
    // Сообщения результатов (контракт callback/журнала сверки)
    // ------------------------------------------------------------------

    protected static String successResultMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                                 long sequence, OffsetDateTime occurredAt) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"marker\":\"s06-wp06-02\",\"sum\":42},"
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    protected static String failureResultMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                                 long sequence, OffsetDateTime occurredAt, String errorMessage) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"FAILURE\",\"errorMessage\":\"" + errorMessage + "\","
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    // ------------------------------------------------------------------
    // Ожидание условий планировщика
    // ------------------------------------------------------------------

    protected static void awaitUntil(BooleanSupplier condition, java.time.Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(condition.getAsBoolean())
                .as("условие не выполнено за %s", timeout)
                .isTrue();
    }

    protected static MockHttpServletRequestBuilder withKey(MockHttpServletRequestBuilder request, String key) {
        return request.header("Idempotency-Key", key);
    }
}
