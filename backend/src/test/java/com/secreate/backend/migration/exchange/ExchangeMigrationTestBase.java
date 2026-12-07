package com.secreate.backend.migration.exchange;

import org.flywaydb.core.Flyway;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * Общее окружение миграционных проверок WP-01-03: один разделяемый PostgreSQL 16
 * на Testcontainers, к которому миграции основной БД применяются напрямую через
 * Flyway API и JDBC. Spring DataSource и контекст приложения не используются;
 * проверки смотрят только на версию V2 и не зависят от числа применённых миграций.
 */
abstract class ExchangeMigrationTestBase {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
        flyway().migrate();
    }

    static Flyway flyway() {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load();
    }

    static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
