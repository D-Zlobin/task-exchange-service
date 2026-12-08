package com.secreate.backend.integration.results;

import com.secreate.backend.security.UnauthenticatedCallbackRecorder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Проводка обработчика входящих результатов callback: репозиторий PostgreSQL,
 * реестр входящих ошибок и транзакционный сервис. Часы вынесены в Clock для
 * детерминированных проверок (те же управляемые часы, что у доставки).
 */
@Configuration
public class ResultsIntegrationConfiguration {

    @Bean
    public ReceivedResultRepository receivedResultRepository(JdbcTemplate jdbcTemplate) {
        return new ReceivedResultRepository(jdbcTemplate);
    }

    @Bean
    public InboundErrorRecorder inboundErrorRecorder(JdbcTemplate jdbcTemplate) {
        return new InboundErrorRecorder(jdbcTemplate);
    }

    @Bean
    public ResultProcessingService resultProcessingService(PlatformTransactionManager transactionManager,
                                                           ReceivedResultRepository repository,
                                                           InboundErrorRecorder errorRecorder,
                                                           Clock deliveryClock) {
        return new ResultProcessingService(transactionManager, repository, errorRecorder, deliveryClock);
    }

    /**
     * Запись неаутентифицированного callback (П09): фильтр сервисной
     * аутентификации фиксирует анонимное сообщение с неверным или отсутствующим
     * токеном до отказа цепочки авторизации; тело и заголовки не сохраняются.
     */
    @Bean
    public UnauthenticatedCallbackRecorder unauthenticatedCallbackRecorder(InboundErrorRecorder errorRecorder,
                                                                           Clock deliveryClock) {
        return () -> errorRecorder.recordUnauthenticated(
                OffsetDateTime.ofInstant(deliveryClock.instant(), ZoneOffset.UTC));
    }
}
