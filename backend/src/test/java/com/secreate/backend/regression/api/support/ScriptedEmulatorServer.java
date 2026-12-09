package com.secreate.backend.regression.api.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Подменный внешний эмулятор консолидированного API-набора WP-06-02: один
 * сервер обслуживает оба исходящих контракта основного backend — приём
 * заданий POST /external-api/tasks (скрипт ответов по принципу очереди,
 * последний шаг повторяется) и курсорную выдачу результатов
 * GET /external-api/results?after=&limit= для сверки. Каждый принятый запрос
 * захватывается (метод, путь, query, сервисный токен, тело), чтобы набор
 * проверял реальные HTTP-обмены, а не подмену клиентов.
 */
public final class ScriptedEmulatorServer implements AutoCloseable {

    /** Шаг скрипта приёма заданий. */
    public sealed interface DeliveryScript {

        /** Фиксированный статус и тело ответа. */
        record Fixed(int status, String body) implements DeliveryScript {
        }

        /** Корректное подтверждение приёма 202, собранное из принятого запроса. */
        enum AcceptEcho implements DeliveryScript {
            INSTANCE
        }
    }

    /** Элемент внешнего журнала результатов: sequence и сырое сообщение. */
    public record JournalItem(long sequence, String rawJson) {
    }

    public record CapturedRequest(String method, String path, String query, String serviceToken, String body) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final List<DeliveryScript> deliveryScript;
    private final AtomicInteger cursor = new AtomicInteger();
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private volatile List<JournalItem> journal = List.of();

    private ScriptedEmulatorServer(HttpServer server, List<DeliveryScript> deliveryScript) {
        this.server = server;
        this.deliveryScript = deliveryScript;
    }

    public static ScriptedEmulatorServer start(DeliveryScript... deliveryScript) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ScriptedEmulatorServer fake = new ScriptedEmulatorServer(server, List.of(deliveryScript));
            server.createContext("/external-api/tasks", fake::handleDelivery);
            server.createContext("/external-api/results", fake::handleJournal);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return fake;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось запустить подменный эмулятор", e);
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public List<CapturedRequest> captured() {
        return List.copyOf(captured);
    }

    public List<CapturedRequest> capturedDeliveryPosts() {
        return captured().stream().filter(request -> request.method().equals("POST")).toList();
    }

    public int requestCount() {
        return captured.size();
    }

    /** Заменяет журнал результатов для курсорной выдачи сверки. */
    public void respondWithJournal(List<JournalItem> items) {
        List<JournalItem> sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparingLong(JournalItem::sequence));
        journal = List.copyOf(sorted);
    }

    private void handleDelivery(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        captured.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getQuery(),
                exchange.getRequestHeaders().getFirst("X-Service-Token"), body));
        try {
            DeliveryScript step = deliveryScript.get(Math.min(cursor.getAndIncrement(), deliveryScript.size() - 1));
            switch (step) {
                case DeliveryScript.Fixed fixed -> respond(exchange, fixed.status(), fixed.body());
                case DeliveryScript.AcceptEcho ignored -> respond(exchange, 202, acceptBody(body));
            }
        } finally {
            exchange.close();
        }
    }

    private void handleJournal(HttpExchange exchange) throws IOException {
        captured.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getQuery(),
                exchange.getRequestHeaders().getFirst("X-Service-Token"), null));
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"status\":405,\"code\":\"METHOD_NOT_ALLOWED\"}");
                return;
            }
            long after = parseLongParam(exchange.getRequestURI().getQuery(), "after", 0);
            int limit = (int) parseLongParam(exchange.getRequestURI().getQuery(), "limit", 100);
            List<JournalItem> eligible = journal.stream()
                    .filter(item -> item.sequence() > after)
                    .toList();
            List<JournalItem> page = eligible.size() > limit ? eligible.subList(0, limit) : eligible;
            long nextCursor = page.isEmpty() ? after : page.get(page.size() - 1).sequence();
            boolean hasMore = eligible.size() > page.size();
            StringBuilder body = new StringBuilder("{\"items\":[");
            for (int i = 0; i < page.size(); i++) {
                if (i > 0) {
                    body.append(',');
                }
                body.append(page.get(i).rawJson());
            }
            body.append("],\"nextCursor\":").append(nextCursor)
                    .append(",\"hasMore\":").append(hasMore).append('}');
            respond(exchange, 200, body.toString());
        } finally {
            exchange.close();
        }
    }

    private static long parseLongParam(String query, String name, long fallback) {
        if (query == null) {
            return fallback;
        }
        for (String pair : query.split("&")) {
            String[] keyValue = pair.split("=", 2);
            if (keyValue.length == 2 && keyValue[0].equals(name)) {
                try {
                    return Long.parseLong(keyValue[1]);
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String acceptBody(String requestBody) {
        try {
            JsonNode request = JSON.readTree(requestBody);
            return JSON.writeValueAsString(JSON.createObjectNode()
                    .put("businessTaskId", request.get("businessTaskId").asText())
                    .put("operationId", request.get("operationId").asText())
                    .put("status", "ACCEPTED"));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
