package com.secreate.emulator.management.read;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Защита read-only контура консоли: анонимные запросы и внутренняя cookie
 * SECREATE_SESSION не проходят (401, JSON ErrorResponse); изменяющие методы на
 * read-путях отклоняются и не меняют журналы, счётчики и активный пресет.
 */
class ManagementReadSecurityAndImmutabilityTest extends ManagementReadTestSupport {

    private static final List<String> READ_PATHS = List.of(
            "/management/api/state",
            "/management/api/tasks",
            "/management/api/tasks/550e8400-e29b-41d4-a716-446655440000",
            "/management/api/operations",
            "/management/api/executions");

    @Test
    void anonymousIsRejectedOnEveryReadEndpoint() {
        for (String path : READ_PATHS) {
            ResponseEntity<String> response = get(path, null);
            assertThat(response.getStatusCode()).as("GET %s", path).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(response.getBody()).as("GET %s", path)
                    .contains("\"status\":401")
                    .contains("\"code\":\"UNAUTHORIZED\"")
                    .contains("\"path\":\"" + path + "\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void internalSessionCookieDoesNotAuthenticateReadEndpoints() {
        for (String path : READ_PATHS) {
            ResponseEntity<String> response = get(path, "SECREATE_SESSION=internal-session-id");
            assertThat(response.getStatusCode()).as("GET %s с SECREATE_SESSION", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(response.getBody()).as("GET %s с SECREATE_SESSION", path)
                    .contains("\"code\":\"UNAUTHORIZED\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void mutatingMethodsOnReadPathsAreNotAllowedAndChangeNothing() throws Exception {
        String cookie = ownerCookie();
        String snapshot = getOk("/management/api/state").toString();
        long[] counts = journalCounts();

        List<HttpMethod> methods = List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.PATCH);
        List<String> paths = List.of(
                "/management/api/state",
                "/management/api/tasks",
                "/management/api/tasks/550e8400-e29b-41d4-a716-446655440000",
                "/management/api/operations",
                "/management/api/executions");
        for (String path : paths) {
            for (HttpMethod method : methods) {
                ResponseEntity<String> response = restTemplate.exchange(path, method,
                        new HttpEntity<>(null, headersWith(cookie)), String.class);
                assertThat(response.getStatusCode())
                        .as("%s %s не должен выполняться", method, path)
                        .isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
            }
        }

        assertThat(getOk("/management/api/state").toString()).isEqualTo(snapshot);
        assertThat(journalCounts()).containsExactly(counts);
    }

    private org.springframework.http.HttpHeaders headersWith(String cookie) {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.set(org.springframework.http.HttpHeaders.COOKIE, cookie);
        return headers;
    }

    private long[] journalCounts() {
        return new long[]{
                tableCount("external_task"),
                tableCount("incoming_operation"),
                tableCount("execution"),
                tableCount("result"),
                tableCount("delivery_command"),
                tableCount("delivery_attempt"),
                tableCount("external_audit"),
                jdbcTemplate.queryForObject("SELECT count(*) FROM scenario_state", Long.class)
        };
    }
}
