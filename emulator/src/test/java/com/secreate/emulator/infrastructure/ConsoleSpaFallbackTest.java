package com.secreate.emulator.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ConsoleSpaFallbackTest {

    private static final String INDEX_MARKER = "secreate-console-test-index";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void directDeepLinksReturnConsoleIndex() {
        for (String route : List.of("/", "/login", "/tasks", "/journal", "/audit", "/summary",
                "/tasks/550e8400-e29b-41d4-a716-446655440000")) {
            ResponseEntity<String> response = restTemplate.getForEntity(route, String.class);
            assertThat(response.getStatusCode()).as("GET %s", route).isEqualTo(HttpStatus.OK);
            assertThat(response.getHeaders().getContentType()).as("GET %s", route)
                    .satisfies(mediaType -> assertThat(mediaType.toString()).contains(MediaType.TEXT_HTML_VALUE));
            assertThat(response.getBody()).as("GET %s", route).contains(INDEX_MARKER);
        }
    }

    @Test
    void directIndexHtmlRequestIsServedAsStaticResource() {
        ResponseEntity<String> response = restTemplate.getForEntity("/index.html", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains(INDEX_MARKER);
    }

    @Test
    void actuatorAndApiPathsAreNotRewrittenToIndex() {
        ResponseEntity<String> health = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).contains("\"status\":\"UP\"");

        // С WP-02-03 весь /management/api/** защищён серверной сессией владельца:
        // анонимный запрос отклоняется фильтром безопасности ещё до маршрутизации.
        for (String path : List.of("/management/api", "/management/api/tasks",
                "/external-api/tasks", "/external-api")) {
            ResponseEntity<String> protectedApi = restTemplate.getForEntity(path, String.class);
            assertThat(protectedApi.getStatusCode()).as("GET %s", path).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(protectedApi.getBody()).as("GET %s", path).doesNotContain(INDEX_MARKER);
        }

        ResponseEntity<String> unknownActuator = restTemplate.getForEntity("/actuator/unknown-endpoint", String.class);
        assertThat(unknownActuator.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknownActuator.getBody()).doesNotContain(INDEX_MARKER);
    }

    @Test
    void apiJsonErrorsKeepTheirShape() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        ResponseEntity<String> response = restTemplate.exchange("/management/api/unknown",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);

        // Анонимный доступ к управляющему контуру закрыт сессией владельца (WP-02-03).
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody())
                .contains("\"status\":401")
                .contains("\"code\":\"UNAUTHORIZED\"")
                .doesNotContain(INDEX_MARKER);
    }

    @Test
    void existingStaticAssetsAreServedWithoutFallback() {
        ResponseEntity<String> response = restTemplate.getForEntity("/assets/app.js", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("__secreateConsoleTestAsset");
    }

    @Test
    void missingAssetsStayNotFound() {
        for (String assetPath : List.of("/assets/missing-42.js", "/favicon.ico", "/assets/app.css")) {
            ResponseEntity<String> response = restTemplate.getForEntity(assetPath, String.class);
            assertThat(response.getStatusCode()).as("GET %s", assetPath).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(response.getBody()).as("GET %s", assetPath).doesNotContain(INDEX_MARKER);
        }
    }

    @Test
    void unknownClientRouteUsesIndexForClientSideNotFoundPage() {
        ResponseEntity<String> response = restTemplate.getForEntity("/no/such/client/route", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains(INDEX_MARKER);
    }
}
