package com.secreate.backend.infrastructure;

import com.secreate.backend.BackendApplication;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.net.ConnectException;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * При недоступной собственной БД backend не стартует как готовый сервис:
 * попытка поднять контекст завершается исключением до публикации готовности.
 */
class StartupWithoutDatabaseTests {

    @Test
    void applicationFailsToStartWhenMainDatabaseIsUnavailable() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(BackendApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/unreachable",
                        "spring.datasource.username=secreate",
                        "spring.datasource.password=secreate",
                        "logging.level.root=error")
                .run())
                .isInstanceOf(RuntimeException.class)
                .satisfies(exception -> assertThat(Throwables.getRootCause(exception))
                        .isInstanceOfAny(ConnectException.class, SQLException.class));
    }
}
