package com.secreate.emulator.management.security;

import com.secreate.emulator.management.ManagementApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Анонимный доступ к управляющему контуру консоли: всё /management/api/**
 * (реализованное и будущее) требует серверную сессию владельца и отклоняется
 * с JSON-ошибкой 401; к внутренней cookie SECREATE_SESSION контур не привязан.
 */
class ManagementApiAnonymousAccessTest extends ManagementApiTestBase {

    @Test
    void anonymousMeIsRejectedWithJsonError() {
        ResponseEntity<String> response = get("/management/api/me", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody())
                .contains("\"status\":401")
                .contains("\"code\":\"UNAUTHORIZED\"")
                .contains("\"path\":\"/management/api/me\"")
                .contains("\"timestamp\"");
        assertNoStackTrace(response.getBody());
    }

    @Test
    void anonymousIsRejectedOnEntireManagementContour() {
        List<String> paths = List.of(
                "/management/api/state",
                "/management/api/tasks",
                "/management/api/tasks/550e8400-e29b-41d4-a716-446655440000",
                "/management/api/operations",
                "/management/api/executions",
                "/management/api/results",
                "/management/api/audit",
                "/management/api/scenario",
                "/management/api/results/release",
                "/management/api/auth/unknown",
                "/management/api/future-endpoint");

        for (String path : paths) {
            ResponseEntity<String> response = get(path, null);
            assertThat(response.getStatusCode()).as("GET %s", path).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(response.getBody()).as("GET %s", path)
                    .contains("\"code\":\"UNAUTHORIZED\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void anonymousWriteAttemptsAreRejectedOnEntireManagementContour() {
        for (String path : List.of("/management/api/scenario",
                "/management/api/tasks/550e8400-e29b-41d4-a716-446655440000/results")) {
            ResponseEntity<String> response = post(path, null);
            assertThat(response.getStatusCode()).as("POST %s", path).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void anonymousRequestsDoNotCreateOwnerSession() {
        ResponseEntity<String> response = get("/management/api/me", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(hasSessionSetCookie(response))
                .as("анонимный отклонённый запрос не должен создавать сессию").isFalse();
    }

    @Test
    void internalSessionCookieDoesNotAuthenticateOwnerConsole() {
        ResponseEntity<String> response = get("/management/api/me",
                "SECREATE_SESSION=internal-session-id");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).contains("\"code\":\"UNAUTHORIZED\"");
    }

    @Test
    void internalSessionCookieDoesNotInterfereWithOwnerLogin() {
        ResponseEntity<String> response = login(OWNER_LOGIN, OWNER_PASSWORD,
                "SECREATE_SESSION=internal-session-id");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"login\":\"owner\"");
    }

    @Test
    void actuatorAndStaticConsoleStayOpen() {
        ResponseEntity<String> health = get("/actuator/health", null);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> index = get("/", null);
        assertThat(index.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
