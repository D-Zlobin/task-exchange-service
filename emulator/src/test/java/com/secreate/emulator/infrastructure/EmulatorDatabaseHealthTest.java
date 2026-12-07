package com.secreate.emulator.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class EmulatorDatabaseHealthTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.connection-timeout", () -> "3000");
    }

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void healthReportsDownWhenOwnDatabaseBecomesUnavailable() {
        ResponseEntity<String> healthBefore = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(healthBefore.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healthBefore.getBody()).contains("\"status\":\"UP\"");

        POSTGRES.stop();

        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            ResponseEntity<String> health = restTemplate.getForEntity("/actuator/health", String.class);
            assertThat(health.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(health.getBody()).contains("\"status\":\"DOWN\"");
        });

        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            ResponseEntity<String> readiness = restTemplate.getForEntity("/actuator/health/readiness", String.class);
            assertThat(readiness.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(readiness.getBody()).contains("\"status\":\"DOWN\"");
        });

        ResponseEntity<String> liveness = restTemplate.getForEntity("/actuator/health/liveness", String.class);
        assertThat(liveness.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(liveness.getBody()).contains("\"status\":\"UP\"");
    }
}
