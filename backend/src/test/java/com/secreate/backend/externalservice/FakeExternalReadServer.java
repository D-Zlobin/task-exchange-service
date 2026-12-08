package com.secreate.backend.externalservice;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Локальный подменный эмулятор для реальных HTTP-проверок read-only прокси
 * (WP-04-09): корневой контекст захватывает метод, путь, параметры запроса и
 * заголовок X-Service-Token любого обращения, ответы программируются по
 * точному пути. Захват всех путей позволяет доказать, что прокси обращается
 * только к /external-api/** и никогда — к /management/api/.
 */
public final class FakeExternalReadServer implements AutoCloseable {

    /** Захваченный запрос: метод, декодированный путь, параметры запроса и сервисный токен. */
    public record CapturedRequest(String method, String rawPath, String path,
                                  Map<String, String> query, String serviceToken) {
    }

    /** Фиксированный ответ-заглушка. */
    public record Stub(int status, String body) {
    }

    private final HttpServer server;
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final Map<String, Function<CapturedRequest, Stub>> responders = new ConcurrentHashMap<>();
    private volatile Function<CapturedRequest, Stub> defaultResponder = request -> new Stub(404,
            "{\"status\":404,\"code\":\"NOT_FOUND\",\"message\":\"Путь не найден\",\"path\":\""
                    + request.path() + "\"}");

    private FakeExternalReadServer(HttpServer server) {
        this.server = server;
    }

    public static FakeExternalReadServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeExternalReadServer fake = new FakeExternalReadServer(server);
            server.createContext("/", fake::handle);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return fake;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось запустить подменный эмулятор чтения", e);
        }
    }

    /** Свободный loopback-порт без слушающего сервера: гарантированный отказ соединения. */
    public static int reserveClosedPort() {
        FakeExternalReadServer probe = start();
        int port = probe.server.getAddress().getPort();
        probe.close();
        return port;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Фиксированный ответ для точного пути. */
    public void respond(String path, int status, String body) {
        responders.put(path, request -> new Stub(status, body));
    }

    /** Произвольный ответ для точного пути. */
    public void respond(String path, Function<CapturedRequest, Stub> responder) {
        responders.put(path, responder);
    }

    public List<CapturedRequest> captured() {
        return List.copyOf(captured);
    }

    public List<CapturedRequest> capturedFor(String path) {
        return captured.stream().filter(request -> request.path().equals(path)).toList();
    }

    public CapturedRequest lastRequest() {
        List<CapturedRequest> all = captured();
        return all.get(all.size() - 1);
    }

    public int requestCount() {
        return captured.size();
    }

    public void reset() {
        captured.clear();
        responders.clear();
    }

    private void handle(HttpExchange exchange) throws IOException {
        CapturedRequest request = new CapturedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getPath(),
                parseQuery(exchange.getRequestURI().getRawQuery()),
                exchange.getRequestHeaders().getFirst("X-Service-Token"));
        captured.add(request);
        try {
            Stub stub = responders.getOrDefault(request.path(), defaultResponder).apply(request);
            byte[] bytes = stub.body() == null ? new byte[0] : stub.body().getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(stub.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
        } finally {
            exchange.close();
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            params.put(URLDecoder.decode(parts[0], UTF_8),
                    parts.length > 1 ? URLDecoder.decode(parts[1], UTF_8) : "");
        }
        return params;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
