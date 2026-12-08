package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сервисная аутентификация контура сверки: каждый запрос требует заголовок
 * X-Service-Token; браузерная сессия владельца консоли его не заменяет.
 * Отказ — 401 по схеме ErrorResponse без раскрытия журнала и внутренних деталей.
 */
class ReconciliationResultsSecurityTest extends ReconciliationApiTestBase {

    @Test
    void missingTokenIsRejectedWithContractError() {
        ResponseEntity<String> response = getResults("?after=0&limit=10", null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        JsonNode error = readJson(response);
        assertThat(error.get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(error.get("status").asInt()).isEqualTo(401);
        assertThat(error.get("path").asText()).isEqualTo(RESULTS_PATH);
        assertThat(error.has("items")).isFalse();
        assertNoStackTrace(response.getBody());
    }

    @Test
    void wrongTokenIsRejected() {
        ResponseEntity<String> response = getResults("?after=0", "wrong-token");

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        JsonNode error = readJson(response);
        assertThat(error.get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(error.has("items")).isFalse();
    }

    @Test
    void ownerSessionCookieDoesNotReplaceServiceToken() {
        ResponseEntity<String> login = loginOwner();
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String cookie = "EMULATOR_OWNER_SESSION=" + sessionCookieValue(login);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, cookie);

        ResponseEntity<String> response = restTemplate.exchange(RESULTS_PATH, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(readJson(response).get("code").asText()).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void validTokenIsAccepted() {
        ResponseEntity<String> response = getResults("?after=0&limit=1", SERVICE_TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(readJson(response).has("items")).isTrue();
    }
}
