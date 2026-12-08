package com.secreate.backend.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.backend.report.ActualSuccessQuery;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозная проверка GET /api/dashboard в полном контексте приложения с
 * реальной цепочкой Spring Security и PostgreSQL 16: руководитель получает
 * 200 с показателями, остальные роли и аноним — 403/401, изменяющие методы
 * запрещены даже при существующем контроллере. Реализация ActualSuccessQuery
 * подменена контролируемым бином с фиксированным значением: succeededTasks
 * обязан прийти именно из общего контракта, а не из дублированного запроса;
 * интеграционную связь с реализацией WP-04-02 проверяет координатор.
 * Фикстура использует состояние ACTION_REQUIRED, которое фоновый планировщик
 * доставки не выбирает, поэтому тики полного контекста на показатели не
 * влияют; сравнение идёт дельтами, очистка не требуется.
 */
@SpringBootTest
@AutoConfigureMockMvc
class DashboardSecurityPostgresTest {

    private static final long CONTROLLED_ACTUAL_SUCCESS = 42L;
    private static final String SESSION_COOKIE = "SECREATE_SESSION";

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void mainDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TestConfiguration
    static class ControlledActualSuccessQueryConfiguration {

        @Bean
        ActualSuccessQuery actualSuccessQuery() {
            return () -> CONTROLLED_ACTUAL_SUCCESS;
        }
    }

    @Test
    void managerReadsDashboardWithActualSuccessFromSharedContract() throws Exception {
        String token = login("manager", "manager-password");

        String body = mockMvc.perform(get("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.succeededTasks").value((int) CONTROLLED_ACTUAL_SUCCESS))
                .andReturn().getResponse().getContentAsString();

        JsonNode json = objectMapper.readTree(body);
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "totalTasks", "pendingTasks", "actionRequiredTasks",
                "manuallyClosedTasks", "succeededTasks", "executionErrorTasks");
        assertThat(body).doesNotContain("password", "token", "secret", "stackTrace", "Exception");
    }

    @Test
    void dashboardCountersReflectSavedTasks() throws Exception {
        String token = login("manager", "manager-password");
        JsonNode before = readDashboard(token);

        UUID initiatorId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        Timestamp now = Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant());
        jdbcTemplate.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at)"
                        + " VALUES (?, ?, 'hash-for-tests', 'INITIATOR', 'Фикстура панели', true, ?)",
                initiatorId, "dash-fixture-" + UUID.randomUUID(), now);
        jdbcTemplate.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at)"
                        + " VALUES (?, ?, 'Задание панели', 'фикстура счётчиков', ?)",
                taskId, initiatorId, now);
        jdbcTemplate.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'ACTION_REQUIRED', NULL, 3, ?)",
                taskId, now);

        JsonNode after = readDashboard(token);
        assertThat(after.get("totalTasks").longValue()).isEqualTo(before.get("totalTasks").longValue() + 1);
        assertThat(after.get("actionRequiredTasks").longValue())
                .isEqualTo(before.get("actionRequiredTasks").longValue() + 1);
        assertThat(after.get("succeededTasks").longValue()).isEqualTo(CONTROLLED_ACTUAL_SUCCESS);
    }

    @Test
    void otherRolesAndAnonymousAreRejected() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String operator = login("operator", "operator-password");

        mockMvc.perform(get("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, initiator)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, operator)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/dashboard"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void modifyingMethodsOnDashboardAreDeniedEvenForManager() throws Exception {
        String token = login("manager", "manager-password");

        mockMvc.perform(post("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, token)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, token)))
                .andExpect(status().isForbidden());
    }

    private JsonNode readDashboard(String token) throws Exception {
        String body = mockMvc.perform(get("/api/dashboard").cookie(new Cookie(SESSION_COOKIE, token)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    /** Выполняет вход и возвращает токен cookie серверной сессии. */
    private String login(String login, String password) throws Exception {
        var response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse();
        if (response.getStatus() != 200) {
            throw new IllegalStateException("Вход не выполнен: HTTP " + response.getStatus());
        }
        String setCookie = response.getHeader("Set-Cookie");
        if (setCookie == null) {
            throw new IllegalStateException("Set-Cookie отсутствует");
        }
        String pair = setCookie.split(";", 2)[0];
        return pair.substring((SESSION_COOKIE + "=").length());
    }
}
