package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Read-only граница технического контура: изменяющие методы на read-only
 * ресурсах отклоняются (405) и не меняют журналы, счётчики и активный пресет;
 * сервисный токен не аутентифицирует управляющий контур консоли; существующие
 * операции обмена (POST /external-api/tasks, GET /external-api/results)
 * продолжают работать.
 */
class ExternalReadOnlyImmutabilityTest extends ExternalReadOnlyApiTestBase {

    private static final List<String> READ_PATHS = List.of(
            "/external-api/state",
            "/external-api/tasks",
            "/external-api/tasks/550e8400-e29b-41d4-a716-446655440000",
            "/external-api/operations",
            "/external-api/executions",
            "/external-api/results/journal",
            "/external-api/audit");

    @Test
    void mutatingMethodsOnReadOnlyPathsAreNotAllowedAndChangeNothing() {
        String stateSnapshot = getOk("/external-api/state").toString();
        long[] journals = journalCounts();

        List<org.springframework.http.HttpMethod> methods = List.of(
                org.springframework.http.HttpMethod.POST, org.springframework.http.HttpMethod.PUT,
                org.springframework.http.HttpMethod.PATCH, org.springframework.http.HttpMethod.DELETE);
        for (String path : READ_PATHS) {
            for (org.springframework.http.HttpMethod method : methods) {
                if (method == org.springframework.http.HttpMethod.POST && path.equals("/external-api/tasks")) {
                    // POST /external-api/tasks — легальная операция приёма задания,
                    // её работа проверяется отдельным регрессионным тестом.
                    continue;
                }
                ResponseEntity<String> response = exchange(path, method, SERVICE_TOKEN);
                assertThat(response.getStatusCode())
                        .as("%s %s с сервисным токеном не должен выполняться", method, path)
                        .isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
            }
        }

        assertThat(getOk("/external-api/state").toString()).isEqualTo(stateSnapshot);
        assertThat(journalCounts()).containsExactly(journals);
    }

    @Test
    void mutatingMethodsWithoutTokenAreRejectedAsUnauthorized() {
        for (String path : READ_PATHS) {
            ResponseEntity<String> response = exchange(path, org.springframework.http.HttpMethod.POST, null);
            assertThat(response.getStatusCode()).as("POST %s без токена", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void serviceTokenDoesNotAuthenticateManagementContour() {
        List<String> managementPaths = List.of(
                "/management/api/state",
                "/management/api/tasks",
                "/management/api/operations",
                "/management/api/executions",
                "/management/api/results");
        for (String path : managementPaths) {
            ResponseEntity<String> response = get(path, SERVICE_TOKEN);
            assertThat(response.getStatusCode())
                    .as("GET %s с сервисным токеном вместо сессии владельца", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void taskSubmissionStillWorksWithServiceToken() {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        String body = "{\"businessTaskId\":\"" + businessTaskId + "\",\"operationId\":\"" + operationId
                + "\",\"title\":\"Регрессия приёма\",\"description\":\"Приём работает после добавления"
                + " read-only API\"}";
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.set(TOKEN_HEADER, SERVICE_TOKEN);
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        ResponseEntity<String> response = restTemplate.postForEntity("/external-api/tasks",
                new org.springframework.http.HttpEntity<>(body, headers), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode payload = readJson(response);
        assertThat(payload.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(payload.get("status").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    void reconciliationResultsStillWorksWithServiceToken() {
        ResponseEntity<String> response = get("/external-api/results?after=0&limit=10", SERVICE_TOKEN);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode payload = readJson(response);
        assertThat(payload.has("items")).isTrue();
        assertThat(payload.has("nextCursor")).isTrue();
        assertThat(payload.has("hasMore")).isTrue();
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
