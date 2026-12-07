package com.secreate.backend.infrastructure;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Общее окружение инфраструктурных проверок WP-01-06: один разделяемый
 * PostgreSQL 16 на Testcontainers в паттерне singleton-контейнера — стартует
 * один раз на JVM и не перезапускается между классами, поэтому кэшированный
 * контекст приложения всегда указывает на живую БД. Приложение подключается
 * к нему через DynamicPropertySource и применяет свою цепочку Flyway-миграций.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class InfrastructureTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void mainDatabaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }
}
