package com.secreate.backend.integration.delivery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Реальная HTTP-доставка во внешний эмулятор: POST /external-api/tasks с
 * сервисным токеном X-Service-Token и телом businessTaskId/operationId/
 * title/description/correlationId. Ответы классифицируются строго по контракту
 * эмулятора: 202 + ACCEPTED — подтверждение приёма; 503 и прочие 5xx —
 * временный отказ; 422 — постоянный отказ валидации содержимого; прочие
 * статусы и неразбираемое тело — постоянная ошибка обмена; сетевые сбои —
 * недоступность, таймаут или потеря ответа (все временные).
 */
public class EmulatorDeliveryClient {

    /** Исходящая отправка: новый operationId и correlationId на каждую попытку. */
    public record DeliveryAttempt(UUID businessTaskId, UUID operationId, UUID correlationId,
                                  String title, String description) {
    }

    private static final String PATH = "/external-api/tasks";
    private static final String STATUS_ACCEPTED = "ACCEPTED";

    private final RestClient restClient;
    private final String serviceToken;
    private final JsonMapper json = JsonMapper.builder().build();

    public EmulatorDeliveryClient(String baseUrl, String serviceToken,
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

    public DeliveryAttemptOutcome send(DeliveryAttempt attempt) {
        String requestBody = buildRequestBody(attempt);
        long startedNanos = System.nanoTime();
        try {
            ResponseEntity<String> response = restClient.post()
                    .uri(PATH)
                    .header("X-Service-Token", serviceToken)
                    .header("Accept", "application/json")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .toEntity(String.class);
            return classifyResponse(response.getStatusCode().value(), response.getBody(), startedNanos);
        } catch (ResourceAccessException e) {
            return classifyNetworkError(e, startedNanos);
        } catch (RestClientResponseException e) {
            return classifyHttpError(e.getStatusCode().value(), e.getResponseBodyAsString(), startedNanos);
        }
    }

    private String buildRequestBody(DeliveryAttempt attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("businessTaskId", attempt.businessTaskId().toString());
        body.put("operationId", attempt.operationId().toString());
        body.put("title", attempt.title());
        body.put("description", attempt.description());
        body.put("correlationId", attempt.correlationId().toString());
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Невозможно сериализовать запрос доставки", e);
        }
    }

    private DeliveryAttemptOutcome classifyResponse(int status, String body, long startedNanos) {
        if (status == 202) {
            return parseAcceptedBody(body)
                    .map(payload -> (DeliveryAttemptOutcome) new DeliveryAttemptOutcome.Accepted(
                            payload, durationMs(startedNanos)))
                    .orElseGet(() -> DeliveryAttemptOutcome.Failed.permanent("UNPARSEABLE_RESPONSE",
                            "Синхронный ответ 202 не содержит статуса ACCEPTED",
                            "UNPARSEABLE", sanitizedBody(body), durationMs(startedNanos)));
        }
        return classifyHttpError(status, body, startedNanos);
    }

    private DeliveryAttemptOutcome classifyHttpError(int status, String body, long startedNanos) {
        long durationMs = durationMs(startedNanos);
        if (status == 422) {
            return DeliveryAttemptOutcome.Failed.permanent("PERMANENT_CONTENT_REJECT",
                    "Внешний сервис отклонил содержимое задания (HTTP 422)",
                    "REJECTED_PERMANENT", sanitizedBody(body), durationMs);
        }
        if (status >= 500 && status <= 599) {
            return DeliveryAttemptOutcome.Failed.temporary("TEMPORARY_REJECT",
                    "Временный отказ внешнего сервиса (HTTP " + status + ")",
                    "REJECTED_TEMPORARY", sanitizedBody(body), durationMs);
        }
        return DeliveryAttemptOutcome.Failed.permanent("UNPARSEABLE_RESPONSE",
                "Статус " + status + " не соответствует контракту приёма заданий",
                "UNEXPECTED_STATUS", sanitizedBody(body), durationMs);
    }

    private DeliveryAttemptOutcome classifyNetworkError(ResourceAccessException e, long startedNanos) {
        Throwable root = rootCause(e);
        String errorClass;
        String detail;
        if (root instanceof HttpConnectTimeoutException || isConnectFailure(root)) {
            errorClass = "TEMPORARY_UNAVAILABLE";
            detail = "Внешний сервис недоступен: " + safeMessage(root);
        } else if (root instanceof HttpTimeoutException || root instanceof java.net.SocketTimeoutException) {
            errorClass = "TIMEOUT";
            detail = "Превышен таймаут синхронного ответа: " + safeMessage(root);
        } else if (isLostResponse(root)) {
            errorClass = "LOST_RESPONSE";
            detail = "Ответ на отправленный запрос потерян: " + safeMessage(root);
        } else {
            errorClass = "TEMPORARY_UNAVAILABLE";
            detail = "Сбой обращения к внешнему сервису: " + safeMessage(root);
        }
        return DeliveryAttemptOutcome.Failed.temporary(
                errorClass, detail, "NO_RESPONSE", null, durationMs(startedNanos));
    }

    private Optional<String> parseAcceptedBody(String body) {
        if (body == null || body.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode node = json.readTree(body);
            JsonNode status = node.get("status");
            if (status != null && status.isTextual() && STATUS_ACCEPTED.equals(status.asText())) {
                return Optional.of(body);
            }
            return Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private String sanitizedBody(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            json.readTree(body);
            return body.length() <= 4000 ? body : body.substring(0, 4000);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private boolean isConnectFailure(Throwable root) {
        return root instanceof java.net.ConnectException
                || root instanceof java.net.NoRouteToHostException
                || root instanceof java.net.UnknownHostException;
    }

    private boolean isLostResponse(Throwable root) {
        if (root instanceof java.io.EOFException) {
            return true;
        }
        String message = root.getMessage();
        if (message == null) {
            return false;
        }
        String lowered = message.toLowerCase();
        return lowered.contains("connection reset")
                || lowered.contains("header parser received no bytes")
                || lowered.contains("eof");
    }

    private Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null ? throwable.getClass().getSimpleName() : message;
    }

    private long durationMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
