package com.secreate.backend.externalservice;

import java.time.Duration;

/**
 * Настройки read-only прокси внешнего сервиса: адрес и сервисный токен
 * эмулятора (те же EMULATOR_BASE_URL / EMULATOR_SERVICE_TOKEN, что у
 * исходящей доставки и сверки) и таймауты HTTP-вызовов чтения.
 */
public record ExternalServiceProperties(
        String emulatorBaseUrl,
        String serviceToken,
        Duration connectTimeout,
        Duration readTimeout) {
}
