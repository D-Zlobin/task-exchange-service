package com.secreate.backend.integration.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Реальный HTTP-клиент сверки: GET /external-api/results?after=&limit= с
 * сервисным токеном X-Service-Token (контракт externalGetReconciliationResults).
 * Ответ разбирается строго по схеме ReconciliationResultsResponse: элементы
 * items передаются обработчику результатов в исходном JSON-виде (семантика
 * callback), sequence элемента и nextCursor — только для продвижения курсора.
 * Сбои классифицируются в безопасный текст без токена и заголовков.
 */
public class EmulatorReconciliationClient {

    /** Элемент выборки: сырое сообщение результата и его sequence, если читается. */
    public record Item(String rawJson, Long sequence) {
    }

    /** Итог одной страницы выборки. */
    public sealed interface FetchOutcome {

        record Page(List<Item> items, long nextCursor, boolean hasMore) implements FetchOutcome {
        }

        /** Временный или постоянный сбой чтения; detail безопасен для журнала. */
        record Failure(String detail) implements FetchOutcome {
        }
    }

    private static final String PATH = "/external-api/results";

    private final RestClient restClient;
    private final String serviceToken;
    private final JsonMapper json = JsonMapper.builder().build();

    public EmulatorReconciliationClient(String baseUrl, String serviceToken,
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

    public FetchOutcome fetch(long after, int limit) {
        try {
            ResponseEntity<String> response = restClient.get()
                    .uri(uriBuilder -> uriBuilder.path(PATH)
                            .queryParam("after", after)
                            .queryParam("limit", limit)
                            .build())
                    .header("X-Service-Token", serviceToken)
                    .header("Accept", "application/json")
                    .retrieve()
                    .toEntity(String.class);
            return parsePage(response.getBody());
        } catch (ResourceAccessException e) {
            return new FetchOutcome.Failure(
                    "Внешний сервис недоступен при сверке: " + safeMessage(rootCause(e)));
        } catch (RestClientResponseException e) {
            return new FetchOutcome.Failure(
                    "Внешний сервис отклонил чтение результатов сверки (HTTP "
                            + e.getStatusCode().value() + ")");
        }
    }

    private FetchOutcome parsePage(String body) {
        JsonNode root;
        try {
            root = body == null ? null : json.readTree(body);
        } catch (Exception e) {
            root = null;
        }
        if (root == null || !root.isObject()) {
            return new FetchOutcome.Failure("Ответ сверки не является JSON-объектом");
        }
        JsonNode itemsNode = root.get("items");
        JsonNode nextCursorNode = root.get("nextCursor");
        JsonNode hasMoreNode = root.get("hasMore");
        if (itemsNode == null || !itemsNode.isArray()
                || nextCursorNode == null || !nextCursorNode.isIntegralNumber()
                || nextCursorNode.longValue() < 0
                || hasMoreNode == null || !hasMoreNode.isBoolean()) {
            return new FetchOutcome.Failure(
                    "Ответ сверки не соответствует схеме ReconciliationResultsResponse");
        }
        List<Item> items = new ArrayList<>();
        for (JsonNode item : itemsNode) {
            items.add(new Item(item.toString(), readSequence(item)));
        }
        return new FetchOutcome.Page(List.copyOf(items), nextCursorNode.longValue(), hasMoreNode.booleanValue());
    }

    private Long readSequence(JsonNode item) {
        JsonNode sequence = item == null ? null : item.get("sequence");
        if (sequence != null && sequence.isIntegralNumber() && sequence.canConvertToLong()
                && sequence.longValue() >= 0) {
            return sequence.longValue();
        }
        return null;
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
}
