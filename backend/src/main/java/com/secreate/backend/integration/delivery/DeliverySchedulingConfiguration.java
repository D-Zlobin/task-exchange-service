package com.secreate.backend.integration.delivery;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.util.Random;

/**
 * Проводка исходящей доставки: планировщик, обработчик очереди, HTTP-клиент
 * эмулятора и политика повторов. Адрес и сервисный токен читаются из
 * переменных среды EMULATOR_BASE_URL / EMULATOR_SERVICE_TOKEN (переопределяются
 * свойствами secreate.delivery.*), таймауты и паузы — конфигурируемые, чтобы
 * проверки могли работать быстро и детерминированно. Clock и Random инжектируются
 * для управляемых часов в тестах.
 */
@Configuration
@EnableScheduling
public class DeliverySchedulingConfiguration {

    @Bean
    public Clock deliveryClock() {
        return Clock.systemUTC();
    }

    @Bean
    public DeliverySchedulerProperties deliverySchedulerProperties(
            @Value("${secreate.delivery.emulator-base-url:${EMULATOR_BASE_URL:http://localhost:8081}}")
            String emulatorBaseUrl,
            @Value("${secreate.delivery.service-token:${EMULATOR_SERVICE_TOKEN:secreate-local-service-token}}")
            String serviceToken,
            @Value("${secreate.delivery.connect-timeout:PT3S}") Duration connectTimeout,
            @Value("${secreate.delivery.read-timeout:PT10S}") Duration readTimeout,
            @Value("${secreate.delivery.scheduler-delay:PT1S}") Duration schedulerDelay,
            @Value("${secreate.delivery.scheduler-initial-delay:PT1S}") Duration schedulerInitialDelay,
            @Value("${secreate.delivery.retry-base-delay:PT2S}") Duration retryBaseDelay,
            @Value("${secreate.delivery.retry-max-delay:PT60S}") Duration retryMaxDelay,
            @Value("${secreate.delivery.retry-jitter:0.2}") double retryJitter,
            @Value("${secreate.delivery.batch-size:25}") int batchSize) {
        return new DeliverySchedulerProperties(emulatorBaseUrl, serviceToken, connectTimeout, readTimeout,
                schedulerDelay, schedulerInitialDelay, retryBaseDelay, retryMaxDelay, retryJitter, batchSize);
    }

    @Bean
    public DeliveryQueueRepository deliveryQueueRepository(JdbcTemplate jdbcTemplate) {
        return new DeliveryQueueRepository(jdbcTemplate);
    }

    @Bean
    public DeliveryBackoffPolicy deliveryBackoffPolicy(DeliverySchedulerProperties properties) {
        return new DeliveryBackoffPolicy(properties.retryBaseDelay(), properties.retryMaxDelay(),
                properties.retryJitter(), new Random());
    }

    @Bean
    public EmulatorDeliveryClient emulatorDeliveryClient(DeliverySchedulerProperties properties) {
        return new EmulatorDeliveryClient(properties.emulatorBaseUrl(), properties.serviceToken(),
                properties.connectTimeout(), properties.readTimeout());
    }

    @Bean
    public DeliveryProcessor deliveryProcessor(PlatformTransactionManager transactionManager,
                                               DeliveryQueueRepository repository,
                                               EmulatorDeliveryClient client,
                                               DeliveryBackoffPolicy backoffPolicy,
                                               Clock deliveryClock,
                                               DeliverySchedulerProperties properties) {
        return new DeliveryProcessor(transactionManager, repository, client, backoffPolicy,
                deliveryClock, properties.batchSize());
    }

    @Bean
    public DeliveryScheduler deliveryScheduler(DeliveryProcessor processor) {
        return new DeliveryScheduler(processor);
    }
}
