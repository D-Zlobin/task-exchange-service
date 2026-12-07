package com.secreate.backend.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Health endpoint реального приложения с доступной основной БД отвечает UP.
 */
class DatabaseHealthTests extends InfrastructureTestBase {

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void healthReportsUpWhenMainDatabaseIsAvailable() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }
}
