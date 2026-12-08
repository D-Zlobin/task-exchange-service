package com.secreate.backend.integration.reconciliation;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Локальный подменный эмулятор для реальных HTTP-проверок сверки: endpoint
 * GET /external-api/results с параметрами after/limit, захват запросов
 * (курсор, лимит, заголовок сервисного токена) и наблюдение максимальной
 * конкурентности обработчиков. Режим журнала воспроизводит семантику
 * WP-03-09E: элементы с sequence > after, срез по limit, nextCursor — sequence
 * последнего элемента страницы (при пустой выборке — переданный after),
 * hasMore — признак остатка. Режим сбоя отвечает фиксированным статусом.
 */
public final class FakeReconciliationServer implements AutoCloseable {

    /** Элемент внешнего журнала: монотонный sequence и сырое тело сообщения. */
    public record JournalItem(long sequence, String messageJson) {
    }

    /** Фиксированный ответ-заглушка. */
    public record Stub(int status, String body) {
    }

    public record CapturedRequest(long after, int limit, String serviceToken) {
    }

    private final HttpServer server;
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private volatile Function<CapturedRequest, Stub> responder = request -> emptyPage(request.after());
    private volatile long delayMs;

    private FakeReconciliationServer(HttpServer server) {
        this.server = server;
    }

    public static FakeReconciliationServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeReconciliationServer fake = new FakeReconciliationServer(server);
            server.createContext("/external-api/results", fake::handle);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return fake;
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось запустить подменный эмулятор сверки", e);
        }
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Журнальный режим: страницы строятся из списка по правилам контракта. */
    public void respondWithJournal(List<JournalItem> journal) {
        List<JournalItem> sorted = journal.stream()
                .sorted(java.util.Comparator.comparingLong(JournalItem::sequence))
                .toList();
        responder = request -> {
            List<JournalItem> remaining = sorted.stream()
                    .filter(item -> item.sequence() > request.after())
                    .toList();
            List<JournalItem> page = remaining.stream().limit(request.limit()).toList();
            long nextCursor = page.isEmpty() ? request.after() : page.get(page.size() - 1).sequence();
            boolean hasMore = remaining.size() > page.size();
            StringBuilder items = new StringBuilder("[");
            for (int i = 0; i < page.size(); i++) {
                if (i > 0) {
                    items.append(',');
                }
                items.append(page.get(i).messageJson());
            }
            items.append(']');
            return new Stub(200, "{\"items\":" + items + ",\"nextCursor\":" + nextCursor
                    + ",\"hasMore\":" + hasMore + "}");
        };
    }

    /** Режим сбоя: фиксированный статус и тело на любую выборку. */
    public void failWith(int status, String body) {
        responder = request -> new Stub(status, body);
    }

    /** Произвольный ответ по запросу. */
    public void respondWith(Function<CapturedRequest, Stub> custom) {
        responder = custom;
    }

    public void delayMs(long delay) {
        this.delayMs = delay;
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

    public CapturedRequest lastRequest() {
        List<CapturedRequest> all = captured();
        return all.get(all.size() - 1);
    }

    private static Stub emptyPage(long after) {
        return new Stub(200, "{\"items\":[],\"nextCursor\":" + after + ",\"hasMore\":false}");
    }

    private void handle(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        long after = parseLong(query.get("after"), 0);
        int limit = (int) parseLong(query.get("limit"), 100);
        CapturedRequest request = new CapturedRequest(after, limit,
                exchange.getRequestHeaders().getFirst("X-Service-Token"));
        captured.add(request);
        int nowInFlight = inFlight.incrementAndGet();
        maxInFlight.accumulateAndGet(nowInFlight, Math::max);
        try {
            long delay = delayMs;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Stub stub = responder.apply(request);
            respond(exchange, stub);
        } finally {
            inFlight.decrementAndGet();
            exchange.close();
        }
    }

    private void respond(HttpExchange exchange, Stub stub) throws IOException {
        byte[] bytes = stub.body() == null ? new byte[0] : stub.body().getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(stub.status(), bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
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

    private static long parseLong(String raw, long defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    /** Удобный сборщик журнала для сценариев. */
    public static List<JournalItem> journal(JournalItem... items) {
        List<JournalItem> list = new ArrayList<>(List.of(items));
        list.sort(java.util.Comparator.comparingLong(JournalItem::sequence));
        return list;
    }
}
