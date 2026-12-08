package com.secreate.backend.externalservice;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Оркестрация read-only чтения внешнего сервиса: делегирует реальный
 * HTTP-вызов клиенту, фиксирует время последней успешной попытки чтения
 * (только 2xx-проекции; пустой журнал — успешное чтение, а не признак
 * недоступности) и превращает сбой в явную ExternalReadException с этим
 * временем. Ответы не кэшируются и не подменяются: каждый запрос идёт к
 * эмулятору, поэтому устаревшие данные никогда не выдаются за актуальные.
 * Отметка последнего успеха общая для всего канала чтения и монотонна
 * (защита от обратного скачка часов).
 */
public class ExternalServiceReadService {

    private static final Logger log = LoggerFactory.getLogger(ExternalServiceReadService.class);

    /** Ответ прокси: HTTP-статус и тело эмулятора без изменений. */
    public record ProxyResponse(int status, String body) {
    }

    private final EmulatorReadClient client;
    private final Clock clock;
    private final AtomicReference<Instant> lastSuccessfulReadAt = new AtomicReference<>();

    public ExternalServiceReadService(EmulatorReadClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    /**
     * Читает ресурс эмулятора и возвращает его ответ без изменений
     * (2xx-проекция или доменная 4xx-ошибка эмулятора по схеме ErrorResponse).
     * Сбой чтения приводит к ExternalReadException с временем последней
     * успешной попытки.
     */
    public ProxyResponse read(String pathTemplate, Map<String, String> queryParams, Object... uriVariables) {
        EmulatorReadClient.ReadOutcome outcome = client.get(pathTemplate, queryParams, uriVariables);
        if (outcome instanceof EmulatorReadClient.ReadOutcome.Passthrough passthrough) {
            if (passthrough.status() >= 200 && passthrough.status() < 300) {
                markSuccessfulRead();
            }
            return new ProxyResponse(passthrough.status(), passthrough.body());
        }
        String publicMessage = ((EmulatorReadClient.ReadOutcome.Failure) outcome).publicMessage();
        log.warn("Сбой чтения внешнего сервиса {}: {}", pathTemplate, publicMessage);
        throw new ExternalReadException(
                "Не удалось прочитать данные внешнего сервиса. " + publicMessage,
                lastSuccessfulReadAt());
    }

    /** Время последней успешной попытки чтения эмулятора, UTC; null — успешных чтений ещё не было. */
    public Instant lastSuccessfulReadAt() {
        return lastSuccessfulReadAt.get();
    }

    private void markSuccessfulRead() {
        Instant now = clock.instant();
        lastSuccessfulReadAt.updateAndGet(previous ->
                previous == null || now.isAfter(previous) ? now : previous);
    }
}
