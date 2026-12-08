package com.secreate.backend.operator.actions;

import com.secreate.backend.integration.delivery.DeliveryProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/**
 * Проводка ручных действий оператора: репозиторий PostgreSQL и транзакционный
 * сервис retry/manual-close. Часы — общий deliveryClock для детерминированных
 * проверок (те же управляемые часы, что у доставки и результатов). Контроллер
 * собирается компонентным сканированием; карточку ответа поставляет
 * operator/read (WP-03-11).
 */
@Configuration
public class OperatorTaskActionsConfiguration {

    @Bean
    public OperatorTaskActionRepository operatorTaskActionRepository(JdbcTemplate jdbcTemplate) {
        return new OperatorTaskActionRepository(jdbcTemplate);
    }

    @Bean
    public OperatorTaskActionService operatorTaskActionService(PlatformTransactionManager transactionManager,
                                                               OperatorTaskActionRepository repository,
                                                               DeliveryProcessor deliveryProcessor,
                                                               Clock deliveryClock) {
        return new OperatorTaskActionService(transactionManager, repository, deliveryProcessor, deliveryClock);
    }
}
