package com.secreate.backend.infrastructure;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JDBC smoke: DataSource приложения указывает на контейнер основной БД
 * и выполняет запросы к ключевым таблицам схемы.
 */
class JdbcSmokeTests extends InfrastructureTestBase {

    private static final List<String> KEY_TABLES = List.of(
            "users", "tasks", "delivery_queue", "received_results", "inbound_errors", "task_history");

    @Autowired
    DataSource dataSource;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void dataSourceIsBoundToMainPostgreSql() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        HikariDataSource hikari = (HikariDataSource) dataSource;

        String expectedEndpoint = POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432);
        assertThat(hikari.getJdbcUrl())
                .startsWith("jdbc:postgresql://")
                .contains(expectedEndpoint);
        assertThat(hikari.getUsername()).isEqualTo(POSTGRES.getUsername());
    }

    @Test
    void keyTablesAreQueryable() {
        assertThat(jdbcTemplate.queryForObject("select 1", Integer.class)).isEqualTo(1);

        for (String table : KEY_TABLES) {
            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from " + table, Integer.class);
            assertThat(count).isNotNull().isGreaterThanOrEqualTo(0);
        }
    }
}
