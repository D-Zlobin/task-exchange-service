package com.secreate.backend.externalservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Реальный HTTP-клиент технического read-only API эмулятора
 * (контур /external-api/**, WP-04-04): каждый вызов — GET с сервисным
 * токеном X-Service-Token, ответ возвращается без изменений (прозрачная
 * проекция). Изменяющих вызовов клиент не выполняет, управляющий контур
 * /management/api/ не используется.
 *
 * Классификация ответа: 2xx с JSON-объектом и доменные 4xx эмулятора
 * (VALIDATION_ERROR, NOT_FOUND и т.п. в схеме ErrorResponse) передаются
 * вызывающему без изменений; отказ сервисной аутентификации эмулятора
 * (401/403), ответы 5xx и сбои соединения — это сбой чтения (Failure) с
 * безопасным текстом без токена, заголовков и тела ответа.
 */
public class EmulatorReadClient {

    /** Итог одного чтения: либо ответ эмулятора для прозрачной передачи, либо сбой чтения. */
    public sealed interface ReadOutcome {

        /** Ответ эмулятора, который прокси возвращает без изменений (2xx-проекция или доменная 4xx-ошибка). */
        record Passthrough(int status, String body) implements ReadOutcome {
        }

        /** Сбой чтения; publicMessage безопасен для ответа API и не содержит секретов. */
        record Failure(String publicMessage) implements ReadOutcome {
        }
    }

    private final RestClient restClient;
    private final String serviceToken;
    private final JsonMapper json = JsonMapper.builder().build();

    public EmulatorReadClient(String baseUrl, String serviceToken,
                              Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
        this.serviceToken = serviceToken;
    }

    /**
     * Выполняет GET к эмулятору: pathTemplate может содержать переменные
     * ({businessTaskId}), которые подставляются с URI-кодированием; параметры
     * запроса добавляются к URI в переданном виде.
     */
    public ReadOutcome get(String pathTemplate, Map<String, String> queryParams, Object... uriVariables) {
        try {
            UpstreamReply reply = restClient.get()
                    .uri(uriBuilder -> {
                        var builder = uriBuilder.path(pathTemplate);
                        queryParams.forEach(builder::queryParam);
                        return builder.build(uriVariables);
                    })
                    .header("X-Service-Token", serviceToken)
                    .header("Accept", MediaType.APPLICATION_JSON_VALUE)
                    .exchange((request, response) -> new UpstreamReply(
                            response.getStatusCode().value(), response.bodyTo(String.class)));
            return classify(reply);
        } catch (ResourceAccessException e) {
            return new ReadOutcome.Failure(
                    "Внешний сервис недоступен при чтении (" + connectionDetail(e) + ")");
        }
    }

    /** Безопасная категория транспортного сбоя без классов исключений, адресов и секретов. */
    private String connectionDetail(Throwable throwable) {
        Throwable root = rootCause(throwable);
        if (root instanceof java.net.ConnectException) {
            return "соединение отклонено";
        }
        if (root instanceof java.net.http.HttpTimeoutException
                || root instanceof java.net.SocketTimeoutException) {
            return "истёк таймаут чтения";
        }
        return "сбой соединения";
    }

    private ReadOutcome classify(UpstreamReply reply) {
        int status = reply.status();
        if (status >= 200 && status < 300) {
            if (isJsonObject(reply.body())) {
                return new ReadOutcome.Passthrough(status, reply.body());
            }
            return new ReadOutcome.Failure(
                    "Внешний сервис вернул ответ в неожиданном формате (HTTP " + status + ")");
        }
        if (status == 401 || status == 403) {
            return new ReadOutcome.Failure(
                    "Внешний сервис отклонил сервисную аутентификацию (HTTP " + status + ")");
        }
        if (status >= 400 && status < 500) {
            return new ReadOutcome.Passthrough(status, reply.body());
        }
        return new ReadOutcome.Failure(
                "Внешний сервис ответил временной ошибкой (HTTP " + status + ")");
    }

    private boolean isJsonObject(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode node = json.readTree(body);
            return node != null && node.isObject();
        } catch (Exception e) {
            return false;
        }
    }

    private Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private record UpstreamReply(int status, String body) {
    }
}
