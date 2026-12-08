package com.secreate.backend.externalservice;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Проверка физической недоступности эмулятора для read-only прокси WP-04-09:
 * base-url указывает на порт без слушающего сервера, поэтому каждый вызов
 * завершается реальным отказом TCP-соединения. Все семь ресурсов отвечают
 * явной 502 EXTERNAL_READ_ERROR с lastSuccessfulReadAt = null (в этом
 * контексте успешных чтений не было) вместо пустого журнала; тело ошибки не
 * содержит сервисный токен, stack trace и данные выборок. Контекст приложения
 * отдельный, чтобы гарантировать отсутствие успешных чтений до проверок.
 */
@SpringBootTest(properties = {
        "secreate.externalservice.service-token=test-wave4b-down-token",
        "secreate.externalservice.connect-timeout=PT1S",
        "secreate.externalservice.read-timeout=PT2S",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-initial-delay=PT10M"
})
@AutoConfigureMockMvc
class ExternalServiceDownApiTest {

    private static final String BASE = "/api/external-service";
    private static final String SESSION_COOKIE = "SECREATE_SESSION";
    private static final String SERVICE_TOKEN = "test-wave4b-down-token";
    private static final String TASK_ID = "99999999-8888-7777-6666-555555555555";

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();
    private static final int CLOSED_PORT = FakeExternalReadServer.reserveClosedPort();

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
        registry.add("secreate.externalservice.emulator-base-url",
                () -> "http://127.0.0.1:" + CLOSED_PORT);
    }

    @Autowired
    MockMvc mockMvc;

    @Test
    void everyResourceReturnsExplicitReadErrorWhenEmulatorIsDown() throws Exception {
        String operator = login("operator", "operator-password");
        String manager = login("manager", "manager-password");

        Map<String, List<String>> resources = Map.of(
                BASE + "/state", List.of(operator, manager),
                BASE + "/tasks", List.of(operator, manager),
                BASE + "/tasks/" + TASK_ID, List.of(operator, manager),
                BASE + "/operations", List.of(operator),
                BASE + "/executions", List.of(operator),
                BASE + "/results", List.of(manager),
                BASE + "/audit", List.of(manager));

        for (Map.Entry<String, List<String>> resource : resources.entrySet()) {
            for (String token : resource.getValue()) {
                MvcResult result = mockMvc.perform(get(resource.getKey()).cookie(sessionCookie(token)))
                        .andExpect(status().isBadGateway())
                        .andExpect(jsonPath("$.status").value(502))
                        .andExpect(jsonPath("$.code").value("EXTERNAL_READ_ERROR"))
                        .andExpect(jsonPath("$.path").value(resource.getKey()))
                        .andExpect(jsonPath("$.timestamp").exists())
                        .andExpect(jsonPath("$.message").isString())
                        // Успешных чтений в этом контуре не было: явный null по схеме контракта.
                        .andExpect(jsonPath("$.lastSuccessfulReadAt")
                                .value(org.hamcrest.Matchers.nullValue()))
                        .andReturn();
                String body = result.getResponse().getContentAsString();
                assertThat(body).contains("недоступен").contains("\"lastSuccessfulReadAt\":null");
                assertThat(body).contains("недоступен");
                assertThat(body).doesNotContain(SERVICE_TOKEN).doesNotContain("Exception")
                        .doesNotContain("content").doesNotContain("totalElements");
            }
        }
    }

    private String login(String login, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String setCookie = result.getResponse().getHeader("Set-Cookie");
        if (setCookie == null) {
            throw new IllegalStateException("Set-Cookie отсутствует после входа");
        }
        return setCookie.split(";", 2)[0].substring((SESSION_COOKIE + "=").length());
    }

    private Cookie sessionCookie(String token) {
        return new Cookie(SESSION_COOKIE, token);
    }
}
