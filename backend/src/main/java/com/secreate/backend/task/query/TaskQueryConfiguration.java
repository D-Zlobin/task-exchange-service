package com.secreate.backend.task.query;

import com.secreate.backend.task.query.api.TaskQueryController;
import com.secreate.backend.task.query.domain.TaskQueryService;
import com.secreate.backend.task.query.persistence.TaskQueryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Проводка query-части заданий: read-only сервис поверх JdbcTemplate
 * автоконфигурации Spring Boot. Состояние не изменяется: только SELECT из
 * основной БД.
 */
@Configuration
public class TaskQueryConfiguration {

    @Bean
    public TaskQueryRepository taskQueryRepository(JdbcTemplate jdbcTemplate) {
        return new TaskQueryRepository(jdbcTemplate);
    }

    @Bean
    public TaskQueryService taskQueryService(TaskQueryRepository repository) {
        return new TaskQueryService(repository);
    }

    @Bean
    public TaskQueryController taskQueryController(TaskQueryService service) {
        return new TaskQueryController(service);
    }
}
