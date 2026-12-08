package com.secreate.emulator.callback;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Независимый реальный HTTP-сервер-получатель callback: принимает POST
 * /api/integration/results основного backend, фиксирует заголовки и тело
 * каждого запроса и отвечает настраиваемым статусом (202/503) или задержкой
 * (имитация недоступности и таймаута). Слушает действительно случайный порт
 * (bind на порт 0) — фиксированные порты не используются.
 */
public final class CallbackReceiverServer implements AutoCloseable {

    private final HttpServer server;
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger responseStatus = new AtomicInteger(202);
    private final AtomicLong responseDelayMs = new AtomicLong(0);

    private CallbackReceiverServer(HttpServer server) {
        this.server = server;
    }

    public static CallbackReceiverServer start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CallbackReceiverServer receiver = new CallbackReceiverServer(server);
        server.createContext("/api/integration/results", receiver::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        return receiver;
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new CapturedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Service-Token"),
                exchange.getRequestHeaders().getFirst("Content-Type"),
                body));
        long delayMs = responseDelayMs.get();
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(responseStatus.get(), response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    public List<CapturedRequest> requests() {
        return List.copyOf(requests);
    }

    public void respondStatus(int status) {
        responseStatus.set(status);
    }

    public void respondWithDelay(long delayMs) {
        responseDelayMs.set(delayMs);
    }

    public void reset() {
        requests.clear();
        responseStatus.set(202);
        responseDelayMs.set(0);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public record CapturedRequest(String method, String path, String serviceToken, String contentType,
                                  String body) {
    }
}
