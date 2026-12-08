package com.secreate.backend.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Общее окружение профильных проверок WP-02-01: один разделяемый PostgreSQL 16
 * на Testcontainers (паттерн singleton-контейнера), приложение подключается к
 * нему через DynamicPropertySource и применяет полную цепочку миграций,
 * включая V4 с демонстрационными пользователями. HTTP-проверки идут через
 * MockMvc с полной цепочкой Spring Security.
 */
@SpringBootTest
@AutoConfigureMockMvc
abstract class SecurityTestBase {

    static final String SESSION_COOKIE = "SECREATE_SESSION";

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

    @Autowired
    ObjectMapper objectMapper;

    /** Выполняет вход и возвращает токен cookie серверной сессии. */
    String login(String login, String password) throws Exception {
        var response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andReturn().getResponse();
        if (response.getStatus() != 200) {
            throw new IllegalStateException("Вход не выполнен: HTTP " + response.getStatus());
        }
        return extractCookieValue(response.getHeader("Set-Cookie"));
    }

    Cookie sessionCookie(String token) {
        return new Cookie(SESSION_COOKIE, token);
    }

    String extractCookieValue(String setCookieHeader) {
        if (setCookieHeader == null) {
            throw new IllegalStateException("Set-Cookie отсутствует");
        }
        String pair = setCookieHeader.split(";", 2)[0];
        String prefix = SESSION_COOKIE + "=";
        if (!pair.startsWith(prefix)) {
            throw new IllegalStateException("Неожиданный Set-Cookie: " + setCookieHeader);
        }
        return pair.substring(prefix.length());
    }

    ResultActions performWithSession(String method, String path, String token) throws Exception {
        var request = switch (method) {
            case "GET" -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path);
            case "POST" -> post(path);
            default -> throw new IllegalArgumentException(method);
        };
        return mockMvc.perform(request.cookie(sessionCookie(token)));
    }

    JsonNode readJson(String body) throws Exception {
        return objectMapper.readTree(body);
    }

    /** 401 с ErrorResponse контракта без stack trace. */
    void assertUnauthorized(ResultActions actions) throws Exception {
        actions.andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.path").exists());
    }
}
