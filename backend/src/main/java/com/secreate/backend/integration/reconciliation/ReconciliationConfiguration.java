package com.secreate.backend.integration.reconciliation;

import com.secreate.backend.integration.results.ResultProcessingService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;

/**
 * Проводка сверки: HTTP-клиент эмулятора, репозиторий PostgreSQL, прогон,
 * планировщик и read-сервис журнала запусков. Адрес и сервисный токен читаются
 * из EMULATOR_BASE_URL / EMULATOR_SERVICE_TOKEN (переопределяются свойствами
 * secreate.reconciliation.*) — те же переменные, что у исходящей доставки.
 * Интервал планировщика — secreate.reconciliation.scheduler-delay (по
 * умолчанию 5000 мс) с отдельным scheduler-initial-delay; часы общие с
 * доставкой и приёмом результатов для управляемых проверок.
 */
@Configuration
public class ReconciliationConfiguration {

    @Bean
    public ReconciliationProperties reconciliationProperties(
            @Value("${secreate.reconciliation.emulator-base-url:${EMULATOR_BASE_URL:http://localhost:8081}}")
            String emulatorBaseUrl,
            @Value("${secreate.reconciliation.service-token:${EMULATOR_SERVICE_TOKEN:secreate-local-service-token}}")
            String serviceToken,
            @Value("${secreate.reconciliation.connect-timeout:PT3S}") Duration connectTimeout,
            @Value("${secreate.reconciliation.read-timeout:PT10S}") Duration readTimeout,
            @Value("${secreate.reconciliation.page-limit:100}") int pageLimit,
            @Value("${secreate.reconciliation.max-pages-per-run:100}") int maxPagesPerRun,
            @Value("${secreate.reconciliation.manual-lock-timeout:PT30S}") Duration manualLockTimeout) {
        return new ReconciliationProperties(emulatorBaseUrl, serviceToken, connectTimeout, readTimeout,
                pageLimit, maxPagesPerRun, manualLockTimeout);
    }

    @Bean
    public EmulatorReconciliationClient emulatorReconciliationClient(ReconciliationProperties properties) {
        return new EmulatorReconciliationClient(properties.emulatorBaseUrl(), properties.serviceToken(),
                properties.connectTimeout(), properties.readTimeout());
    }

    @Bean
    public ReconciliationRepository reconciliationRepository(JdbcTemplate jdbcTemplate) {
        return new ReconciliationRepository(jdbcTemplate);
    }

    @Bean
    public ReconciliationRunner reconciliationRunner(PlatformTransactionManager transactionManager,
                                                     ReconciliationRepository repository,
                                                     EmulatorReconciliationClient client,
                                                     ResultProcessingService processingService,
                                                     Clock deliveryClock,
                                                     ReconciliationProperties properties) {
        return new ReconciliationRunner(transactionManager, repository, client, processingService,
                deliveryClock, properties);
    }

    @Bean
    public ReconciliationScheduler reconciliationScheduler(ReconciliationRunner runner) {
        return new ReconciliationScheduler(runner);
    }

    @Bean
    public ReconciliationQueryService reconciliationQueryService(ReconciliationRepository repository) {
        return new ReconciliationQueryService(repository);
    }
}
