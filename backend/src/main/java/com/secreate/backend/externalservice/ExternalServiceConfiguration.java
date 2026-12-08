package com.secreate.backend.externalservice;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

/**
 * Проводка read-only прокси внешнего сервиса: HTTP-клиент технического
 * read-only API эмулятора и сервис чтения с отметкой последней успешной
 * попытки. Адрес и сервисный токен читаются из EMULATOR_BASE_URL /
 * EMULATOR_SERVICE_TOKEN (переопределяются свойствами
 * secreate.externalservice.*) — те же переменные, что у исходящей доставки
 * и сверки; таймауты конфигурируемы для быстрых и детерминированных
 * проверок. Часы общие с доставкой, приёмом результатов и сверкой.
 */
@Configuration
public class ExternalServiceConfiguration {

    @Bean
    public ExternalServiceProperties externalServiceProperties(
            @Value("${secreate.externalservice.emulator-base-url:${EMULATOR_BASE_URL:http://localhost:8081}}")
            String emulatorBaseUrl,
            @Value("${secreate.externalservice.service-token:${EMULATOR_SERVICE_TOKEN:secreate-local-service-token}}")
            String serviceToken,
            @Value("${secreate.externalservice.connect-timeout:PT3S}") Duration connectTimeout,
            @Value("${secreate.externalservice.read-timeout:PT10S}") Duration readTimeout) {
        return new ExternalServiceProperties(emulatorBaseUrl, serviceToken, connectTimeout, readTimeout);
    }

    @Bean
    public EmulatorReadClient emulatorReadClient(ExternalServiceProperties properties) {
        return new EmulatorReadClient(properties.emulatorBaseUrl(), properties.serviceToken(),
                properties.connectTimeout(), properties.readTimeout());
    }

    @Bean
    public ExternalServiceReadService externalServiceReadService(EmulatorReadClient client,
                                                                 Clock deliveryClock) {
        return new ExternalServiceReadService(client, deliveryClock);
    }
}
