package com.secreate.backend.operator.read;

import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Проводка read API оператора: репозиторий и read-only сервис поверх
 * JdbcTemplate автоконфигурации Spring Boot. Состояние не изменяется: только
 * SELECT из основной БД. Контроллер регистрируется component-scan.
 */
@Configuration
public class OperatorReadConfiguration {

    @Bean
    public OperatorTaskReadRepository operatorTaskReadRepository(JdbcTemplate jdbcTemplate) {
        return new OperatorTaskReadRepository(jdbcTemplate);
    }

    @Bean
    public OperatorTaskReadService operatorTaskReadService(OperatorTaskReadRepository repository) {
        return new OperatorTaskReadService(repository);
    }
}
