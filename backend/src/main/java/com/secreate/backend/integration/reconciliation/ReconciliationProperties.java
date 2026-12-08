package com.secreate.backend.integration.reconciliation;

import java.time.Duration;

/**
 * Настройки сверки: адрес и сервисный токен эмулятора (те же
 * EMULATOR_BASE_URL / EMULATOR_SERVICE_TOKEN, что у исходящей доставки),
 * таймауты HTTP, размер страницы курсорной выборки (контракт 1..1000),
 * предохранитель числа страниц одного запуска и ограничение ожидания
 * курсорной блокировки для ручного запуска (расписание ждёт без ограничения).
 */
public record ReconciliationProperties(
        String emulatorBaseUrl,
        String serviceToken,
        Duration connectTimeout,
        Duration readTimeout,
        int pageLimit,
        int maxPagesPerRun,
        Duration manualLockTimeout) {

    public ReconciliationProperties {
        if (pageLimit < 1 || pageLimit > 1000) {
            throw new IllegalArgumentException("pageLimit должен быть в диапазоне 1..1000: " + pageLimit);
        }
        if (maxPagesPerRun < 1) {
            throw new IllegalArgumentException("maxPagesPerRun должен быть положительным: " + maxPagesPerRun);
        }
    }
}
