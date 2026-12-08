package com.secreate.emulator.management.auth;

import com.secreate.emulator.management.ManagementApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Вход, выход и текущий владелец консоли: серверная сессия в cookie
 * EMULATOR_OWNER_SESSION (HttpOnly, SameSite=Strict), защита от session
 * fixation, одинаковая 401 на неверный логин/пароль, реальная инвалидация
 * сессии при выходе.
 */
class OwnerLoginLogoutMeTest extends ManagementApiTestBase {

    @org.springframework.beans.factory.annotation.Autowired
    com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Test
    void loginCreatesServerSessionAndReturnsOwnerView() {
        ResponseEntity<String> response = login(OWNER_LOGIN, OWNER_PASSWORD);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody())
                .contains("\"login\":\"owner\"")
                .doesNotContain(OWNER_PASSWORD);
        String setCookie = sessionSetCookie(response);
        assertThat(setCookie)
                .contains("HttpOnly")
                .containsIgnoringCase("SameSite=Strict");
        assertThat(sessionCookieValue(response)).isNotBlank();
    }

    @Test
    void meReturnsOwnerForValidSession() {
        String session = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));

        ResponseEntity<String> me = get("/management/api/me", sessionCookie(session));

        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody()).contains("\"login\":\"owner\"");
    }

    @Test
    void validSessionPassesAuthorizationOnFutureManagementEndpoints() {
        String session = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));

        ResponseEntity<String> response = get("/management/api/tasks", sessionCookie(session));

        assertThat(response.getStatusCode())
                .as("сессия владельца проходит авторизацию (контроллеров read API ещё нет — ожидается 404, "
                        + "после WP-02-09 — 200); главное — не 401/403")
                .isNotIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }

    @Test
    void wrongPasswordAndUnknownLoginGiveIdenticalUnauthorized() throws Exception {
        ResponseEntity<String> wrongPassword = login(OWNER_LOGIN, "not-the-password");
        ResponseEntity<String> unknownLogin = login("no-such-owner", OWNER_PASSWORD);

        assertThat(wrongPassword.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknownLogin.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(errorWithoutTimestamp(unknownLogin.getBody()))
                .isEqualTo(errorWithoutTimestamp(wrongPassword.getBody()));
        assertThat(wrongPassword.getBody())
                .contains("\"status\":401")
                .contains("\"code\":\"UNAUTHORIZED\"");
        assertNoStackTrace(wrongPassword.getBody());
        assertThat(hasSessionSetCookie(wrongPassword)).isFalse();
    }

    @Test
    void blankCredentialsAreValidationError() {
        ResponseEntity<String> response = login(" ", " ");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"fieldErrors\"")
                .contains("\"field\":\"login\"")
                .contains("\"field\":\"password\"");
        assertNoStackTrace(response.getBody());
    }

    @Test
    void malformedJsonIsValidationErrorWithoutSession() {
        ResponseEntity<String> response = restTemplate.postForEntity("/management/api/auth/login",
                new org.springframework.http.HttpEntity<>("{not-json",
                        jsonHeaders()), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).contains("\"code\":\"VALIDATION_ERROR\"");
        assertNoStackTrace(response.getBody());
        assertThat(hasSessionSetCookie(response)).isFalse();
    }

    @Test
    void loginDoesNotReuseAttackerChosenSessionId() {
        ResponseEntity<String> response = login(OWNER_LOGIN, OWNER_PASSWORD,
                SESSION_COOKIE_NAME + "=attacker-fixed-session-id");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(sessionCookieValue(response))
                .as("id сессии после входа не должен совпадать с навязанным")
                .isNotEqualTo("attacker-fixed-session-id");
    }

    @Test
    void repeatedLoginsCreateIndependentSessions() {
        String first = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));
        String second = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));

        assertThat(second).isNotEqualTo(first);
        assertThat(get("/management/api/me", sessionCookie(first)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/management/api/me", sessionCookie(second)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void logoutInvalidatesSessionAndExpiresCookie() {
        String session = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));

        ResponseEntity<String> logout = post("/management/api/auth/logout", sessionCookie(session));

        assertThat(logout.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(sessionSetCookie(logout))
                .contains("Max-Age=0")
                .contains("HttpOnly")
                .containsIgnoringCase("SameSite=Strict");

        ResponseEntity<String> meAfterLogout = get("/management/api/me", sessionCookie(session));
        assertThat(meAfterLogout.getStatusCode())
                .as("инвалидированная сессия больше не принимается")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void logoutWithoutSessionIsSuccessfulNoOp() {
        ResponseEntity<String> logout = post("/management/api/auth/logout", null);

        assertThat(logout.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void ownerSessionDoesNotDependOnInternalSessionCookie() {
        String session = sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));

        ResponseEntity<String> me = get("/management/api/me",
                "SECREATE_SESSION=whatever; " + sessionCookie(session));

        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private static String sessionCookie(String value) {
        return SESSION_COOKIE_NAME + "=" + value;
    }

    private String errorWithoutTimestamp(String body) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode node =
                (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(body);
        node.remove("timestamp");
        return node.toString();
    }

    private static org.springframework.http.HttpHeaders jsonHeaders() {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return headers;
    }
}
