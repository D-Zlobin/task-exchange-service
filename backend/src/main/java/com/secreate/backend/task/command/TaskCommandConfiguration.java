package com.secreate.backend.task.command;

import com.secreate.backend.task.command.api.TaskCommandController;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.command.persistence.TaskCommandRepository;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Проводка command-части заданий: JdbcTemplate и менеджер транзакций приходят
 * из автоконфигурации Spring Boot (spring-boot-starter-jdbc).
 */
@Configuration
public class TaskCommandConfiguration {

    @Bean
    public TaskCommandRepository taskCommandRepository(JdbcTemplate jdbcTemplate) {
        return new TaskCommandRepository(jdbcTemplate);
    }

    @Bean
    public TaskDetailsAssembler taskDetailsAssembler(JdbcTemplate jdbcTemplate) {
        return new TaskDetailsAssembler(jdbcTemplate);
    }

    @Bean
    public TaskCommandService taskCommandService(PlatformTransactionManager transactionManager,
                                                 TaskCommandRepository repository,
                                                 TaskDetailsAssembler assembler) {
        return new TaskCommandService(transactionManager, repository, assembler);
    }

    @Bean
    public TaskCommandController taskCommandController(TaskCommandService service) {
        return new TaskCommandController(service);
    }
}
