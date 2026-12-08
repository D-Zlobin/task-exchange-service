package com.secreate.emulator.callback;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.time.Duration;

/**
 * Инфраструктура исходящего callback-контура: планировщик автоматических
 * доставок и HTTP-клиент основного backend. Адрес и токен основного приложения
 * задаются конфигурацией (MAIN_BACKEND_BASE_URL, MAIN_BACKEND_SERVICE_TOKEN);
 * локальные значения по умолчанию соответствуют демонстрационному контуру.
 */
@Configuration
@EnableScheduling
public class CallbackSchedulingConfig {

    @Bean
    RestClient mainBackendCallbackRestClient(
            @Value("${MAIN_BACKEND_BASE_URL:http://localhost:8080}") String baseUrl,
            @Value("${CALLBACK_CONNECT_TIMEOUT_MS:2000}") int connectTimeoutMs,
            @Value("${CALLBACK_READ_TIMEOUT_MS:5000}") int readTimeoutMs) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }
}
