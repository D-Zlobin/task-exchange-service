package com.secreate.emulator.callback;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.OffsetDateTime;

/**
 * Реальная HTTP-отправка результата в основной backend: POST /api/integration/results
 * с сервисной аутентификацией X-Service-Token. Основной backend не подменяется
 * внутренним вызовом; любой ответ (включая ошибочный статус) и сетевой сбой
 * возвращаются вызывающему коду для журналирования попытки.
 */
@Component
public class MainBackendCallbackClient {

    static final String TOKEN_HEADER = "X-Service-Token";
    static final String RESULTS_PATH = "/api/integration/results";

    private final RestClient restClient;
    private final String serviceToken;
    private final ResultMessageFactory messageFactory;

    public MainBackendCallbackClient(
            @Qualifier("mainBackendCallbackRestClient") RestClient restClient,
            @Value("${MAIN_BACKEND_SERVICE_TOKEN:secreate-local-service-token}") String serviceToken,
            ResultMessageFactory messageFactory) {
        this.restClient = restClient;
        this.serviceToken = serviceToken;
        this.messageFactory = messageFactory;
    }

    /**
     * Отправка одного ResultMessage. Успех — только HTTP 2xx; иной статус и
     * недоступность фиксируются без потери диагностики (без секретов).
     */
    public CallbackHttpResult send(PendingDeliveryResult result) {
        JsonNode message = messageFactory.create(result);
        OffsetDateTime startedAt = OffsetDateTime.now();
        try {
            ResponseEntity<String> response = restClient.post()
                    .uri(RESULTS_PATH)
                    .header(TOKEN_HEADER, serviceToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(message)
                    .retrieve()
                    .onStatus(status -> true, (request, clientResponse) -> {
                        // Статусы обрабатываются по значению из ответа, исключение не нужно.
                    })
                    .toEntity(String.class);
            int httpStatus = response.getStatusCode().value();
            if (response.getStatusCode().is2xxSuccessful()) {
                return CallbackHttpResult.success(httpStatus, startedAt, OffsetDateTime.now());
            }
            return CallbackHttpResult.failure(httpStatus, startedAt, OffsetDateTime.now(),
                    "Основной backend ответил статусом " + httpStatus);
        } catch (RestClientException exception) {
            return CallbackHttpResult.failure(null, startedAt, OffsetDateTime.now(),
                    "Основной backend недоступен: " + compactMessage(exception));
        }
    }

    private static String compactMessage(RestClientException exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return exception.getClass().getSimpleName();
        }
        return message.length() <= 512 ? message : message.substring(0, 512);
    }
}
