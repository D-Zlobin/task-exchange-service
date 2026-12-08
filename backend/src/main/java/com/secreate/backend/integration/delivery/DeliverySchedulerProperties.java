package com.secreate.backend.integration.delivery;

import java.time.Duration;

/**
 * Параметры исходящей доставки. Значения собираются в
 * DeliverySchedulingConfiguration: адрес и токен эмулятора читаются из
 * переменных среды EMULATOR_BASE_URL / EMULATOR_SERVICE_TOKEN (переопределяются
 * свойствами secreate.delivery.*), паузы и таймауты конфигурируются для
 * детерминированных быстрых тестов.
 */
public record DeliverySchedulerProperties(

        /** Базовый URL эмулятора; путь /external-api/tasks добавляет клиент. */
        String emulatorBaseUrl,

        /** Сервисный токен заголовка X-Service-Token внешнего контура. */
        String serviceToken,

        /** Таймаут установления TCP-соединения с эмулятором. */
        Duration connectTimeout,

        /** Таймаут получения синхронного ответа (полное ожидание ответа). */
        Duration readTimeout,

        /** Пауза между тиками планировщика. */
        Duration schedulerDelay,

        /** Пауза перед первым тиком после старта приложения. */
        Duration schedulerInitialDelay,

        /** Базовая экспоненциальная пауза повтора (первая попытка). */
        Duration retryBaseDelay,

        /** Потолок экспоненциальной паузы повтора. */
        Duration retryMaxDelay,

        /** Доля jitter от вычисленной паузы, [0, 1]. */
        double retryJitter,

        /** Максимум записей, обрабатываемых одним тиком планировщика. */
        int batchSize) {
}
