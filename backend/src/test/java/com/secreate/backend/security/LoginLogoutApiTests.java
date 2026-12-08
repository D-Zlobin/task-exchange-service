package com.secreate.backend.security;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Вход, выход и текущий пользователь трёх внутренних ролей: cookie серверной
 * сессии SECREATE_SESSION (HttpOnly, SameSite=Strict), хранение только хэша
 * токена и BCrypt-хэша пароля, единая 401 без раскрытия существования логина,
 * смена идентификатора сессии при повторном входе, отзыв сессии при выходе.
 * Изменяющие запросы выполняются без CSRF-токена: защита API построена на
 * SameSite=Strict cookie и JSON, подтверждением служит успешный login/logout.
 */
class LoginLogoutApiTests extends SecurityTestBase {

    private static final Map<String, String> DEMO_USERS = Map.of(
            "initiator", "initiator-password",
            "operator", "operator-password",
            "manager", "manager-password");
    private static final Map<String, String> DEMO_ROLES = Map.of(
            "initiator", "INITIATOR",
            "operator", "OPERATOR",
            "manager", "MANAGER");

    @Test
    void eachDemoUserLogsInAndReceivesSessionCookie() throws Exception {
        for (var entry : DEMO_USERS.entrySet()) {
            var response = mockMvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"login\":\"" + entry.getKey() + "\",\"password\":\"" + entry.getValue() + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.login").value(entry.getKey()))
                    .andExpect(jsonPath("$.role").value(DEMO_ROLES.get(entry.getKey())))
                    .andExpect(jsonPath("$.displayName").isString())
                    .andReturn().getResponse();

            String setCookie = response.getHeader("Set-Cookie");
            assertThat(setCookie)
                    .startsWith(SESSION_COOKIE + "=")
                    .contains("HttpOnly", "SameSite=Strict", "Path=/", "Max-Age=28800")
                    .doesNotContain("Secure");
        }
    }

    @Test
    void sessionPersistsOnlyTokenHashAndLoginUpdatesActivity() throws Exception {
        String token = login("initiator", "initiator-password");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT token_hash, last_seen_at, expires_at, revoked_at FROM user_sessions WHERE token_hash = ?",
                sha256Hex(token));
        assertThat(rows).hasSize(1);
        assertThat((String) rows.get(0).get("token_hash")).isEqualTo(sha256Hex(token));
        assertThat(rows.get(0).get("revoked_at")).isNull();
        assertThat(rows.get(0).get("expires_at")).isNotNull();

        // Сырой токен в БД не хранится нигде.
        List<Map<String, Object>> rawToken = jdbcTemplate.queryForList(
                "SELECT 1 FROM user_sessions WHERE token_hash = ?", token);
        assertThat(rawToken).isEmpty();

        Map<String, Object> user = jdbcTemplate.queryForMap(
                "SELECT password_hash, last_login_at FROM users WHERE login = 'initiator'");
        String passwordHash = (String) user.get("password_hash");
        assertThat(passwordHash).startsWith("$2").doesNotContain("initiator-password");
        assertThat(new BCryptPasswordEncoder().matches("initiator-password", passwordHash)).isTrue();
        assertThat(user.get("last_login_at")).isNotNull();
    }

    @Test
    void wrongPasswordAndUnknownLoginGiveIdenticalUnauthorized() throws Exception {
        String wrongPasswordBody = loginResponseBody("initiator", "not-a-password");
        String unknownLoginBody = loginResponseBody("no-such-user", "not-a-password");

        var wrongPassword = ((com.fasterxml.jackson.databind.node.ObjectNode) readJson(wrongPasswordBody)).without("timestamp");
        var unknownLogin = ((com.fasterxml.jackson.databind.node.ObjectNode) readJson(unknownLoginBody)).without("timestamp");
        assertThat(unknownLogin).isEqualTo(wrongPassword);
        assertThat(unknownLogin.get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(unknownLogin.get("status").asInt()).isEqualTo(401);
        assertThat(wrongPasswordBody).doesNotContain("trace", "stackTrace");
    }

    @Test
    void loginValidationErrorsAreBadRequestWithFieldErrors() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"\",\"password\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("login"))
                .andExpect(jsonPath("$.fieldErrors[0].message").exists());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"user\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("password"));
    }

    @Test
    void meReturnsCurrentUserAndRejectsAnonymous() throws Exception {
        String token = login("operator", "operator-password");

        mockMvc.perform(get("/api/me").cookie(sessionCookie(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.login").value("operator"))
                .andExpect(jsonPath("$.role").value("OPERATOR"));

        assertUnauthorized(mockMvc.perform(get("/api/me")));
    }

    @Test
    void sessionPrincipalNameAllowsTaskCreation() throws Exception {
        String token = login("initiator", "initiator-password");
        String key = java.util.UUID.randomUUID().toString();

        mockMvc.perform(post("/api/tasks")
                        .cookie(sessionCookie(token))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Интеграция сессии\",\"description\":\"Principal должен содержать логин\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.initiatorLogin").value("initiator"))
                .andExpect(jsonPath("$.businessTaskId").isNotEmpty());
    }

    @Test
    void logoutRevokesSessionAndClearsCookie() throws Exception {
        String token = login("manager", "manager-password");

        var response = mockMvc.perform(post("/api/auth/logout").cookie(sessionCookie(token)))
                .andExpect(status().isNoContent())
                .andReturn().getResponse();

        String setCookie = response.getHeader("Set-Cookie");
        assertThat(setCookie)
                .startsWith(SESSION_COOKIE + "=")
                .contains("Max-Age=0", "HttpOnly", "SameSite=Strict", "Path=/");

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT revoked_at FROM user_sessions WHERE token_hash = ?", sha256Hex(token));
        assertThat(row.get("revoked_at")).isNotNull();

        assertUnauthorized(mockMvc.perform(get("/api/me").cookie(sessionCookie(token))));
        assertUnauthorized(mockMvc.perform(post("/api/auth/logout").cookie(sessionCookie(token))));
    }

    @Test
    void loginRotatesPresentedSession() throws Exception {
        String first = login("initiator", "initiator-password");

        var response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"initiator\",\"password\":\"initiator-password\"}")
                        .cookie(sessionCookie(first)))
                .andExpect(status().isOk())
                .andReturn().getResponse();

        String second = extractCookieValue(response.getHeader("Set-Cookie"));
        assertThat(second).isNotEqualTo(first);

        // Прежняя сессия отозвана (смена session id при входе), новая действует.
        assertUnauthorized(mockMvc.perform(get("/api/me").cookie(sessionCookie(first))));
        mockMvc.perform(get("/api/me").cookie(sessionCookie(second)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.login").value("initiator"));
    }

    private String loginResponseBody(String login, String password) throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();
    }

    private String sha256Hex(String raw) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        return java.util.HexFormat.of().formatHex(digest.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
