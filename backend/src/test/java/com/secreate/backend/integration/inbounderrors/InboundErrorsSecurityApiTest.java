package com.secreate.backend.integration.inbounderrors;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ролевая матрица и проводка бинов жизненного цикла входящих ошибок в полном
 * контексте приложения (П09.7, П02): оператор изменяет, руководитель только
 * читает, инициатор и аноним не проходят. Контекст поднимается без сетевого
 * порта (MOCK + MockMvc), PostgreSQL 16 — Testcontainers; планировщики
 * обмена и сверки отодвинуты, чтобы не влиять на проверки.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "secreate.delivery.scheduler-initial-delay=PT10M",
                "secreate.delivery.scheduler-delay=PT10M",
                "secreate.reconciliation.scheduler-initial-delay=PT10M",
                "secreate.reconciliation.scheduler-delay=PT10M"
        })
@AutoConfigureMockMvc
class InboundErrorsSecurityApiTest {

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

    private UUID insertError() {
        UUID publicId = UUID.randomUUID();
        jdbc.update("INSERT INTO inbound_errors (public_id, received_at, error_class, diagnostic,"
                        + " sanitized_payload, auth_passed, status)"
                        + " VALUES (?, ?, 'MALFORMED_PAYLOAD', 'Повреждённое сообщение матрицы',"
                        + " '{}'::jsonb, true, 'OPEN')",
                publicId, Timestamp.from(Instant.now()));
        return publicId;
    }

    private ResultActions getList(String session) throws Exception {
        var request = get("/api/operator/inbound-errors");
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    private ResultActions getDetails(UUID id, String session) throws Exception {
        var request = get("/api/operator/inbound-errors/{id}", id);
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    private ResultActions reprocess(UUID id, String key, String session) throws Exception {
        var request = post("/api/operator/inbound-errors/{id}/reprocess", id)
                .header("Idempotency-Key", key);
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    private ResultActions resolve(UUID id, String key, String session) throws Exception {
        var request = post("/api/operator/inbound-errors/{id}/resolve", id)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"Причина матрицы\"}");
        if (session != null) {
            request = request.cookie(new Cookie(SESSION_COOKIE, session));
        }
        return mockMvc.perform(request);
    }

    @Test
    void anonymousIsUnauthorizedOnAllEndpoints() throws Exception {
        UUID errorId = insertError();

        getList(null).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        getDetails(errorId, null).andExpect(status().isUnauthorized());
        reprocess(errorId, "matrix-key-1", null).andExpect(status().isUnauthorized());
        resolve(errorId, "matrix-key-2", null).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT status FROM inbound_errors WHERE public_id = ?",
                String.class, errorId)).isEqualTo("OPEN");
    }

    @Test
    void initiatorIsForbiddenOnAllEndpoints() throws Exception {
        String initiator = login("initiator", "initiator-password");
        UUID errorId = insertError();

        getList(initiator).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        getDetails(errorId, initiator).andExpect(status().isForbidden());
        reprocess(errorId, "matrix-key-3", initiator).andExpect(status().isForbidden());
        resolve(errorId, "matrix-key-4", initiator).andExpect(status().isForbidden());
    }

    @Test
    void managerReadsButCannotChange() throws Exception {
        String manager = login("manager", "manager-password");
        UUID errorId = insertError();

        getList(manager).andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray());
        getDetails(errorId, manager).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(errorId.toString()))
                .andExpect(jsonPath("$.processingHistory[0].action").value("RECEIVED"));
        reprocess(errorId, "matrix-key-5", manager).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        resolve(errorId, "matrix-key-6", manager).andExpect(status().isForbidden());

        // Отказ руководителя не оставил следов: ни попыток, ни ключей, состояние OPEN.
        assertThat(jdbc.queryForObject("SELECT status FROM inbound_errors WHERE public_id = ?",
                String.class, errorId)).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inbound_error_attempts a"
                        + " JOIN inbound_errors e ON e.id = a.inbound_error_id WHERE e.public_id = ?",
                Long.class, errorId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys k"
                        + " JOIN inbound_errors e ON e.id = k.subject_error_id WHERE e.public_id = ?",
                Long.class, errorId)).isZero();
    }

    @Test
    void operatorReadsAndResolvesThroughRealContext() throws Exception {
        String operator = login("operator", "operator-password");
        UUID errorId = insertError();

        getList(operator).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").isNumber());
        reprocess(errorId, "matrix-key-7", operator).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.processingHistory[1].action").value("REPROCESS_ATTEMPTED"));
        resolve(errorId, "matrix-key-8", operator).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM action_keys k"
                        + " JOIN inbound_errors e ON e.id = k.subject_error_id WHERE e.public_id = ?",
                Long.class, errorId)).isEqualTo(2);
    }
}
