package com.secreate.backend.operator.actions;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.backend.integration.delivery.DeliveryProcessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозные HTTP-проверки POST /api/operator/tasks/{id}/retry и
 * /manual-close в полном контексте приложения (WP-03-10): ролевая матрица,
 * обязательность Idempotency-Key, валидация тела, 404/409 по правилам
 * переходов, идемпотентные повторы и карточка оператора (operator/read,
 * WP-03-11) в ответе. HTTP-доставка заменена mock, поэтому физических
 * отправок во время проверок не было. PostgreSQL 16 — Testcontainers.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "secreate.delivery.scheduler-initial-delay=PT10M",
                "secreate.delivery.scheduler-delay=PT10M"
        })
@AutoConfigureMockMvc
class OperatorTaskActionsApiTest {

    private static final String SESSION_COOKIE = "SECREATE_SESSION";

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void applicationProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @MockitoBean
    DeliveryProcessor deliveryProcessor;

    private String login(String login, String password) throws Exception {
        var response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie).startsWith(SESSION_COOKIE + "=");
        return setCookie.split(";", 2)[0].substring((SESSION_COOKIE + "=").length());
    }

    private String operatorSession() throws Exception {
        return login("operator", "operator-password");
    }

    private UUID insertTask(String exchangeState, int attemptCount) {
        UUID businessTaskId = UUID.randomUUID();
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, '00000000-0000-0000-0000-000000000001', ?, 'Описание', ?)",
                businessTaskId, "API-задание " + businessTaskId, Timestamp.from(Instant.now()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, ?, NULL, ?, ?)",
                businessTaskId, exchangeState, attemptCount, Timestamp.from(Instant.now()));
        return businessTaskId;
    }

    private ResultActions retry(UUID taskId, String key, String session) throws Exception {
        var request = post("/api/operator/tasks/{id}/retry", taskId);
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    private ResultActions close(UUID taskId, String key, String body, String session) throws Exception {
        var request = post("/api/operator/tasks/{id}/manual-close", taskId)
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            request = request.content(body);
        }
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    @Test
    void anonymousCallsAreUnauthorized() throws Exception {
        UUID taskId = insertTask("PENDING_RESULT", 1);

        retry(taskId, "api-key-1", null).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        close(taskId, "api-key-2", "{\"reason\":\"Причина\"}", null)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys WHERE subject_task_id = ?",
                Long.class, taskId)).isZero();
    }

    @Test
    void initiatorAndManagerAreForbidden() throws Exception {
        UUID taskId = insertTask("PENDING_RESULT", 1);
        String initiator = login("initiator", "initiator-password");
        String manager = login("manager", "manager-password");

        retry(taskId, "api-key-3", initiator).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        retry(taskId, "api-key-4", manager).andExpect(status().isForbidden());
        close(taskId, "api-key-5", "{\"reason\":\"Причина\"}", initiator).andExpect(status().isForbidden());
        close(taskId, "api-key-6", "{\"reason\":\"Причина\"}", manager).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys WHERE subject_task_id = ?",
                Long.class, taskId)).isZero();
        assertThat(jdbc.queryForObject("SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("PENDING_RESULT");
    }

    @Test
    void missingOrOverlongIdempotencyKeyIsValidationError() throws Exception {
        String operator = operatorSession();
        UUID taskId = insertTask("PENDING_RESULT", 1);

        retry(taskId, null, operator).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
        retry(taskId, "k".repeat(256), operator).andExpect(status().isBadRequest());
        close(taskId, null, "{\"reason\":\"Причина\"}", operator).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys WHERE subject_task_id = ?",
                Long.class, taskId)).isZero();
    }

    @Test
    void malformedAndUnknownTaskIdsAreRejected() throws Exception {
        String operator = operatorSession();

        mockMvc.perform(post("/api/operator/tasks/not-a-uuid/retry")
                        .header("Idempotency-Key", "api-key-7")
                        .cookie(new Cookie(SESSION_COOKIE, operator)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        retry(UUID.randomUUID(), "api-key-8", operator).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        close(UUID.randomUUID(), "api-key-9", "{\"reason\":\"Причина\"}", operator)
                .andExpect(status().isNotFound());
    }

    @Test
    void closeBodyValidationRejectsMissingAndBlankReason() throws Exception {
        String operator = operatorSession();
        UUID taskId = insertTask("PENDING_RESULT", 1);

        close(taskId, "api-key-10", null, operator).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        close(taskId, "api-key-11", "{\"reason\":\"   \"}", operator).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reason"));
        close(taskId, "api-key-12", "broken-json", operator).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM manual_closures WHERE business_task_id = ?",
                Long.class, taskId)).isZero();
    }

    @Test
    void retryReturnsOperatorDetailsAndReplayIsSideEffectFree() throws Exception {
        String operator = operatorSession();
        UUID taskId = insertTask("PENDING_RESULT", 2);

        var first = retry(taskId, "api-key-13", operator).andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.exchangeState").value("PENDING_SEND"));
        JsonNode details = objectMapper.readTree(first.andReturn().getResponse().getContentAsString());
        assertThat(details.has("attemptCount")).isTrue();

        retry(taskId, "api-key-13", operator).andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("PENDING_SEND"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys WHERE subject_task_id = ? AND action = 'RETRY'",
                Long.class, taskId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_history WHERE business_task_id = ? "
                + "AND event_type = 'RETRY_REQUESTED'", Long.class, taskId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT pending_trigger FROM delivery_queue WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("MANUAL_RETRY");
    }

    @Test
    void closeFixesReasonAndRejectsDifferentReasonAndRetry() throws Exception {
        String operator = operatorSession();
        UUID taskId = insertTask("ACTION_REQUIRED", 1);

        close(taskId, "api-key-14", "{\"reason\":\"Считать выполненным\"}", operator)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("MANUALLY_CLOSED"))
                .andExpect(jsonPath("$.manuallyClosed.reason").value("Считать выполненным"));

        // Повтор той же причины с новым ключом — 200 без нового события.
        close(taskId, "api-key-15", "{\"reason\":\"считать   выполненным\"}", operator)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("MANUALLY_CLOSED"));
        // Другая причина — конфликт, первое закрытие не переписывается.
        close(taskId, "api-key-16", "{\"reason\":\"Иная причина\"}", operator)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        // Retry после подтверждённого закрытия запрещён.
        retry(taskId, "api-key-17", operator).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        assertThat(jdbc.queryForObject("SELECT reason FROM manual_closures WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("Считать выполненным");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_history WHERE business_task_id = ? "
                + "AND event_type = 'MANUALLY_CLOSED'", Long.class, taskId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT next_attempt_at FROM delivery_queue WHERE business_task_id = ?",
                java.sql.Timestamp.class, taskId)).isNull();
    }

    @Test
    void errorResponsesContainNoStackTrace() throws Exception {
        String operator = operatorSession();
        UUID taskId = insertTask("PENDING_RESULT", 1);
        String body = retry(taskId, null, operator)
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("Exception", "stackTrace", "at com.secreate");
    }
}
