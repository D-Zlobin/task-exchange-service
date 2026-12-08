package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сервисная аутентификация технического read-only API: каждый GET контура
 * требует заголовок X-Service-Token; браузерные сессии владельца консоли и
 * внутреннего приложения его не заменяют. Отказ — 401 по схеме ErrorResponse
 * без раскрытия журналов; верный токен открывает чтение всех ресурсов.
 */
class ExternalReadOnlySecurityTest extends ExternalReadOnlyApiTestBase {

    private static final List<String> READ_PATHS = List.of(
            "/external-api/state",
            "/external-api/tasks",
            "/external-api/tasks/550e8400-e29b-41d4-a716-446655440000",
            "/external-api/operations",
            "/external-api/executions",
            "/external-api/results/journal",
            "/external-api/audit");

    @Test
    void missingTokenIsRejectedOnEveryReadEndpoint() {
        for (String path : READ_PATHS) {
            ResponseEntity<String> response = get(path, null);
            assertThat(response.getStatusCode()).as("GET %s без токена", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            JsonNode error = readJson(response);
            assertThat(error.get("code").asText()).as("GET %s", path).isEqualTo("UNAUTHORIZED");
            assertThat(error.get("status").asInt()).as("GET %s", path).isEqualTo(401);
            assertThat(error.get("path").asText()).as("GET %s", path).isEqualTo(path);
            assertThat(error.has("content")).as("GET %s не раскрывает журнал", path).isFalse();
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void wrongTokenIsRejectedOnEveryReadEndpoint() {
        for (String path : READ_PATHS) {
            ResponseEntity<String> response = get(path, "wrong-token");
            assertThat(response.getStatusCode()).as("GET %s с неверным токеном", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(readJson(response).get("code").asText()).as("GET %s", path)
                    .isEqualTo("UNAUTHORIZED");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void ownerSessionCookieDoesNotReplaceServiceToken() {
        ResponseEntity<String> login = loginOwner();
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String ownerCookie = "EMULATOR_OWNER_SESSION=" + sessionCookieValue(login);

        for (String path : READ_PATHS) {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.COOKIE, ownerCookie);
            ResponseEntity<String> response = restTemplate.exchange(path, HttpMethod.GET,
                    new HttpEntity<>(headers), String.class);
            assertThat(response.getStatusCode()).as("GET %s с cookie владельца", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(readJson(response).get("code").asText()).as("GET %s", path)
                    .isEqualTo("UNAUTHORIZED");
        }
    }

    @Test
    void internalSessionCookieDoesNotReplaceServiceToken() {
        for (String path : READ_PATHS) {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.COOKIE, "SECREATE_SESSION=internal-session-id");
            ResponseEntity<String> response = restTemplate.exchange(path, HttpMethod.GET,
                    new HttpEntity<>(headers), String.class);
            assertThat(response.getStatusCode()).as("GET %s с SECREATE_SESSION", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void validTokenOpensEveryReadEndpoint() {
        java.util.UUID businessTaskId = java.util.UUID.randomUUID();
        insertTask(businessTaskId, "Доступ по токену", "NOT_ACCEPTED",
                java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
        List<String> paths = new java.util.ArrayList<>(READ_PATHS);
        paths.set(2, "/external-api/tasks/" + businessTaskId);
        for (String path : paths) {
            ResponseEntity<String> response = get(path, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET %s с верным токеном", path)
                    .isEqualTo(HttpStatus.OK);
        }
    }
}
