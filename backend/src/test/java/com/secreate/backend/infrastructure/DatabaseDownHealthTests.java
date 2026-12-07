package com.secreate.backend.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * После потери собственной БД health переходит в DOWN и возвращает HTTP 503.
 * Контейнер и контекст этого класса изолированы от разделяемого окружения
 * {@link InfrastructureTestBase}, чтобы остановка БД не влияла на другие тесты.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.connection-timeout=2000",
        "secreate.database-down-test=true"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DatabaseDownHealthTests {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void mainDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void healthReportsDownAndHttp503AfterDatabaseLoss() {
        ResponseEntity<String> up = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(up.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(up.getBody()).contains("\"status\":\"UP\"");

        POSTGRES.stop();

        Instant deadline = Instant.now().plus(Duration.ofSeconds(90));
        while (Instant.now().isBefore(deadline)) {
            ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);
            if (response.getStatusCode().value() == 503
                    && response.getBody() != null
                    && response.getBody().contains("\"status\":\"DOWN\"")) {
                return;
            }
            sleepBriefly();
        }
        fail("health не перешёл в DOWN/HTTP 503 после потери основной БД");
    }

    private void sleepBriefly() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("прервано ожидание смены статуса health", e);
        }
    }
}
