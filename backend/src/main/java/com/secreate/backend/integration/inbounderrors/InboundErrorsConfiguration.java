package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.integration.results.ResultProcessingService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/**
 * Проводка жизненного цикла входящих ошибок: репозиторий PostgreSQL и
 * транзакционный сервис поверх общего обработчика результатов (бин
 * WP-03-07). Часы — общий deliveryClock для детерминированных проверок.
 * Контроллер регистрируется component-scan.
 */
@Configuration
public class InboundErrorsConfiguration {

    @Bean
    public InboundErrorRepository inboundErrorRepository(JdbcTemplate jdbcTemplate) {
        return new InboundErrorRepository(jdbcTemplate);
    }

    @Bean
    public InboundErrorService inboundErrorService(PlatformTransactionManager transactionManager,
                                                   InboundErrorRepository repository,
                                                   ResultProcessingService resultProcessingService,
                                                   Clock deliveryClock) {
        return new InboundErrorService(transactionManager, repository, resultProcessingService, deliveryClock);
    }
}
