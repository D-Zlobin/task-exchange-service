package com.secreate.backend.integration.delivery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Локальный подменный эмулятор для реальных HTTP-проверок доставки: скрипт
 * ответов по принципу очереди (последний повторяется), захват принятых
 * запросов (заголовок токена и тело) и наблюдение максимальной конкурентности
 * обработчиков, чтобы гонки воркеров фиксировались сервером, а не только БД.
 */
public final class FakeEmulatorServer implements AutoCloseable {

    /** Скрипт ответа. */
    public sealed interface ResponseScript {

        /** Фиксированный статус и тело с возможной задержкой обработки. */
        record Fixed(int status, String body, long delayMs) implements ResponseScript {

            static Fixed fixed(int status, String body) {
                return new Fixed(status, body, 0);
            }
        }

        /** Корректное подтверждение приёма 202, собранное из принятого запроса. */
        enum AcceptEcho implements ResponseScript {
            INSTANCE
        }

        /** Задержка перед ответом; при превышении таймаута клиента соединение обрывается клиентом. */
        record Hang(long delayMs) implements ResponseScript {
        }
    }

    public record CapturedRequest(String method, String path, String serviceToken, String body) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final List<ResponseScript> script;
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final AtomicInteger cursor = new AtomicInteger();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private final java.util.Map<String, AtomicInteger> inFlightByTask = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, AtomicInteger> maxInFlightByTask = new java.util.concurrent.ConcurrentHashMap<>();

    private FakeEmulatorServer(HttpServer server, List<ResponseScript> script) {
        this.server = server;
        this.script = script;
    }

    public static FakeEmulatorServer start(ResponseScript... script) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeEmulatorServer fake = new FakeEmulatorServer(server, List.of(script));
            server.createContext("/external-api/tasks", fake::handle);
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

    public int requestCount() {
        return captured.size();
    }

    public int maxObservedConcurrency() {
        return maxInFlight.get();
    }

    /** Максимальная конкурентность обработки запросов одного business_task_id. */
    public java.util.Map<String, Integer> maxConcurrencyByTask() {
        java.util.Map<String, Integer> snapshot = new java.util.HashMap<>();
        maxInFlightByTask.forEach((taskId, counter) -> snapshot.put(taskId, counter.get()));
        return snapshot;
    }

    public CapturedRequest lastRequest() {
        List<CapturedRequest> all = captured();
        return all.get(all.size() - 1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
        captured.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Service-Token"), requestBody));
        int nowInFlight = inFlight.incrementAndGet();
        maxInFlight.accumulateAndGet(nowInFlight, Math::max);
        String taskKey = extractTaskKey(requestBody);
        int nowInFlightForTask = inFlightByTask.computeIfAbsent(taskKey, key -> new AtomicInteger())
                .incrementAndGet();
        maxInFlightByTask.computeIfAbsent(taskKey, key -> new AtomicInteger())
                .accumulateAndGet(nowInFlightForTask, Math::max);
        try {
            ResponseScript step = script.get(Math.min(cursor.getAndIncrement(), script.size() - 1));
            switch (step) {
                case ResponseScript.Fixed fixed -> {
                    sleep(fixed.delayMs());
                    respondQuietly(exchange, fixed.status(), fixed.body());
                }
                case ResponseScript.AcceptEcho echo -> respondQuietly(exchange, 202, acceptBody(requestBody));
                case ResponseScript.Hang hang -> {
                    sleep(hang.delayMs());
                    respondQuietly(exchange, 202, acceptBody(requestBody));
                }
            }
        } finally {
            inFlight.decrementAndGet();
            AtomicInteger taskCounter = inFlightByTask.get(taskKey);
            if (taskCounter != null) {
                taskCounter.decrementAndGet();
            }
            exchange.close();
        }
    }

    private static String extractTaskKey(String requestBody) {
        try {
            return JSON.readTree(requestBody).get("businessTaskId").asText();
        } catch (Exception e) {
            return "<unparsed>";
        }
    }

    private void sleep(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void respondQuietly(HttpExchange exchange, int status, String body) {
        try {
            respond(exchange, status, body);
        } catch (IOException e) {
            // Клиент уже ушёл по таймауту — обрыв соединения штатен для сценариев потери ответа.
        }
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
