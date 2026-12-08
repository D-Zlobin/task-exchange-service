package com.secreate.emulator.management.release;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.callback.CallbackReceiverServer;
import com.secreate.emulator.callback.CallbackTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-03-03 ручного release: упорядоченная доставка с
 * намеренными дублями, Idempotency-Key (повтор без второй команды, конфликт
 * тела, новый ключ как новая доставка), целостная валидация (422 без расхода
 * ключа), доступ только владельцу и восстановление после недоступности
 * основного backend. Условия ожидания опираются на состояние БД; HTTP-запросы
 * связываются с результатом по содержимому тела.
 */
class ResultsReleaseApiTest extends CallbackTestBase {

    @Test
    void releaseDeliversOrderedListWithIntentionalDuplicate() throws Exception {
        long seqA = manualResult();
        long seqB = manualResult();
        String a = resultResultId(seqA);
        String b = resultResultId(seqB);
        String cookie = ownerCookie();

        ResponseEntity<String> response = release(cookie, key(), "[" + quoted(a) + "," + quoted(b) + ","
                + quoted(a) + "]");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.get("deliveries")).hasSize(3);
        assertThat(body.get("deliveries").get(0).get("resultId").asText()).isEqualTo(a);
        assertThat(body.get("deliveries").get(1).get("resultId").asText()).isEqualTo(b);
        assertThat(body.get("deliveries").get(2).get("resultId").asText()).isEqualTo(a);
        assertThat(body.get("deliveries").get(0).get("deliveredAt").asText())
                .endsWith("Z");

        awaitUntil("три успешные попытки команды", Duration.ofSeconds(10),
                () -> successAttemptsFor(seqA) == 2 && successAttemptsFor(seqB) == 1);
        List<CallbackReceiverServer.CapturedRequest> ordered = requestsInOrder(a, b, a);
        assertThat(ordered.get(0).serviceToken()).isEqualTo(SERVICE_TOKEN);
        assertThat(ordered.get(0).path()).isEqualTo("/api/integration/results");

        List<Map<String, Object>> commands = jdbcTemplate.queryForList(
                "SELECT * FROM delivery_command WHERE kind = 'MANUAL'");
        assertThat(commands).hasSize(1);
        Map<String, Object> command = commands.get(0);
        assertThat(objectMapper.readTree(command.get("ordered_result_ids").toString()))
                .isEqualTo(objectMapper.readTree("[\"" + a + "\",\"" + b + "\",\"" + a + "\"]"));
        // preset_at_command — снапшот активного пресета на момент команды,
        // а не пресета создания результатов (в тесте активен NORMAL).
        assertThat(command.get("preset_at_command")).isEqualTo("NORMAL");
        Long commandId = (Long) command.get("id");

        List<Map<String, Object>> attempts = jdbcTemplate.queryForList("""
                        SELECT result_seq, position_in_command, status, http_status
                        FROM delivery_attempt WHERE delivery_command_id = ? ORDER BY position_in_command
                        """,
                commandId);
        assertThat(attempts).hasSize(3);
        assertThat(attempts.get(0).get("result_seq")).isEqualTo(seqA);
        assertThat(attempts.get(1).get("result_seq")).isEqualTo(seqB);
        assertThat(attempts.get(2).get("result_seq")).isEqualTo(seqA);
        assertThat(attempts.stream().map(row -> row.get("status"))).containsOnly("SUCCESS");

        Map<String, Object> audit = jdbcTemplate.queryForMap("""
                        SELECT ea.*, oa.login AS owner_login FROM external_audit ea
                        JOIN owner_account oa ON oa.id = ea.actor_owner_account_id
                        WHERE ea.action = 'RESULTS_RELEASED'
                        """);
        assertThat(audit.get("actor_kind")).isEqualTo("USER");
        assertThat(audit.get("owner_login")).isEqualTo("owner");
        assertThat(audit.get("delivery_command_id")).isEqualTo(commandId);
        assertThat(audit.get("preset_at_action")).isEqualTo("NORMAL");
        assertThat(objectMapper.readTree(audit.get("details").toString()))
                .isEqualTo(objectMapper.readTree("{\"resultIds\":[\"" + a + "\",\"" + b + "\",\"" + a + "\"]}"));

        Map<String, Object> claim = onlyClaim();
        assertThat(claim.get("request_hash").toString()).matches("[0-9a-f]{64}");
        assertThat(objectMapper.readTree(claim.get("response_snapshot").toString()))
                .isEqualTo(objectMapper.readTree(response.getBody()));

        assertThat(deliveryStatus(seqA)).isEqualTo("DELIVERED");
        assertThat(deliveryStatus(seqB)).isEqualTo("DELIVERED");
    }

    @Test
    void sameKeyAndBodyReturnSnapshotWithoutSecondCommand() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = key();
        String body = "[" + quoted(id) + "]";

        ResponseEntity<String> first = release(cookie, key, body);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        awaitUntil("первая доставка", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));
        ResponseEntity<String> second = release(cookie, key, body);

        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getBody()).isEqualTo(first.getBody());
        assertThat(count("delivery_command")).isEqualTo(1);
        assertThat(count("delivery_attempt")).isEqualTo(1);
        assertThat(countWhere("external_audit", "action = 'RESULTS_RELEASED'")).isEqualTo(1);
        assertThat(count("idempotency_key")).isEqualTo(1);
        assertThat(successAttemptsFor(seq)).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIsConflict() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = key();
        assertThat(release(cookie, key, "[" + quoted(id) + "]").getStatusCode().value()).isEqualTo(200);
        awaitUntil("первая доставка", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));

        ResponseEntity<String> conflict = release(cookie, key, "[" + quoted(UUID.randomUUID().toString()) + "]");

        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        JsonNode error = objectMapper.readTree(conflict.getBody());
        assertThat(error.get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(error.get("path").asText()).isEqualTo("/management/api/results/release");
        assertThat(count("delivery_command")).isEqualTo(1);
        assertThat(count("delivery_attempt")).isEqualTo(1);
        assertThat(count("idempotency_key")).isEqualTo(1);
    }

    @Test
    void newKeyRedeliversSameResultsAsIntentionalDuplicates() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String body = "[" + quoted(id) + "]";
        assertThat(release(cookie, key(), body).getStatusCode().value()).isEqualTo(200);
        awaitUntil("первая доставка", Duration.ofSeconds(10),
                () -> successAttemptsFor(seq) == 1);

        ResponseEntity<String> second = release(cookie, key(), body);

        assertThat(second.getStatusCode().value()).isEqualTo(200);
        awaitUntil("повторная доставка дубля", Duration.ofSeconds(10),
                () -> successAttemptsFor(seq) == 2);
        assertThat(count("delivery_command")).isEqualTo(2);
        assertThat(countWhere("external_audit", "action = 'RESULTS_RELEASED'")).isEqualTo(2);
        assertThat(count("idempotency_key")).isEqualTo(2);
        // Повторная доставка не создаёт новый результат и не меняет статус.
        assertThat(count("result")).isEqualTo(1);
        assertThat(deliveryStatus(seq)).isEqualTo("DELIVERED");
    }

    @Test
    void unknownResultIdRejectsWholeCommandAndDoesNotConsumeKey() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = key();
        String unknown = UUID.randomUUID().toString();

        ResponseEntity<String> rejected = release(cookie, key, "[" + quoted(id) + "," + quoted(unknown) + "]");

        assertThat(rejected.getStatusCode().value()).isEqualTo(422);
        JsonNode error = objectMapper.readTree(rejected.getBody());
        assertThat(error.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.get("message").asText()).contains("неизвестные resultId");
        assertThat(error.get("fieldErrors")).hasSize(1);
        assertThat(error.get("fieldErrors").get(0).get("message").asText())
                .contains("Результат не найден: " + unknown);
        assertThat(count("delivery_command")).isZero();
        assertThat(count("delivery_attempt")).isZero();
        assertThat(countWhere("external_audit", "action = 'RESULTS_RELEASED'")).isZero();
        assertThat(countWhere("idempotency_key", "key = '" + key + "'")).isZero();

        // Ключ не расходован: исправленная команда с тем же ключом и телом принимается.
        ResponseEntity<String> corrected = release(cookie, key, "[" + quoted(id) + "]");
        assertThat(corrected.getStatusCode().value()).isEqualTo(200);
        awaitUntil("доставка исправленной команды", Duration.ofSeconds(10),
                () -> successAttemptsFor(seq) == 1);
        assertThat(count("idempotency_key")).isEqualTo(1);
    }

    @Test
    void anonymousReleaseRejectedAndMissingKeyIsValidationError() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();

        ResponseEntity<String> anonymous = release(null, key(), "[" + quoted(id) + "]");
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> missingKey = restTemplate.postForEntity("/management/api/results/release",
                new HttpEntity<>("{\"resultIds\":[\"" + id + "\"]}", headers), String.class);
        assertThat(missingKey.getStatusCode().value()).isEqualTo(400);
        assertThat(objectMapper.readTree(missingKey.getBody()).get("code").asText())
                .isEqualTo("VALIDATION_ERROR");

        HttpHeaders blankKeyHeaders = new HttpHeaders();
        blankKeyHeaders.setContentType(MediaType.APPLICATION_JSON);
        blankKeyHeaders.set(HttpHeaders.COOKIE, cookie);
        blankKeyHeaders.set("Idempotency-Key", " ");
        ResponseEntity<String> blankKey = restTemplate.postForEntity("/management/api/results/release",
                new HttpEntity<>("{\"resultIds\":[\"" + id + "\"]}", blankKeyHeaders), String.class);
        assertThat(blankKey.getStatusCode().value()).isEqualTo(400);
        assertThat(objectMapper.readTree(blankKey.getBody()).get("code").asText())
                .isEqualTo("VALIDATION_ERROR");

        assertThat(count("delivery_command")).isZero();
        assertThat(count("delivery_attempt")).isZero();
    }

    @Test
    void backendUnavailableReturns502KeepsKeyAndDeliveryRecoversOnRetry() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = key();
        String body = "[" + quoted(id) + "]";
        RECEIVER.respondStatus(503);

        ResponseEntity<String> unavailable = release(cookie, key, body);

        assertThat(unavailable.getStatusCode().value()).isEqualTo(502);
        JsonNode error = objectMapper.readTree(unavailable.getBody());
        assertThat(error.get("code").asText()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(error.get("message").asText()).contains("недоступен");
        assertThat(countWhere("delivery_attempt", "status = 'FAILURE'")).isEqualTo(1);
        assertThat(countWhere("idempotency_key", "key = '" + key + "'")).isZero();
        assertThat(deliveryStatus(seq)).isEqualTo("PENDING");
        long failedCommands = count("delivery_command");

        RECEIVER.respondStatus(202);
        ResponseEntity<String> recovered = release(cookie, key, body);

        assertThat(recovered.getStatusCode().value()).isEqualTo(200);
        awaitUntil("доставка после восстановления", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));
        assertThat(count("delivery_command")).isEqualTo(failedCommands + 1);
        assertThat(countWhere("idempotency_key", "key = '" + key + "'")).isEqualTo(1);
        assertThat(countWhere("delivery_attempt", "status = 'SUCCESS'")).isEqualTo(1);
    }

    @Test
    void concurrentSameKeyRequestsAreSerializedIntoSingleDelivery() throws Exception {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = key();
        String body = "[" + quoted(id) + "]";
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            Future<ResponseEntity<String>> first = pool.submit(
                    () -> releaseAfter(cookie, key, body, ready));
            Future<ResponseEntity<String>> second = pool.submit(
                    () -> releaseAfter(cookie, key, body, ready));
            ready.await();

            ResponseEntity<String> firstResponse = first.get();
            ResponseEntity<String> secondResponse = second.get();

            assertThat(firstResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(secondResponse.getStatusCode().value()).isEqualTo(200);
            awaitUntil("одна доставка двух параллельных команд", Duration.ofSeconds(20),
                    () -> successAttemptsFor(seq) == 1);
            assertThat(secondResponse.getBody()).isEqualTo(firstResponse.getBody());
            assertThat(count("delivery_command")).isEqualTo(1);
            assertThat(count("delivery_attempt")).isEqualTo(1);
            assertThat(count("idempotency_key")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(deliveryStatus(seq)).isEqualTo("DELIVERED");
    }

    private ResponseEntity<String> releaseAfter(String cookie, String key, String body, CountDownLatch ready)
            throws InterruptedException {
        ready.countDown();
        ready.await();
        return release(cookie, key, body);
    }

    /** Запросы к получателю с телами resultId в указанном порядке (подпоследовательность). */
    private List<CallbackReceiverServer.CapturedRequest> requestsInOrder(String... resultIds) throws Exception {
        awaitUntil("callback для каждого результата", Duration.ofSeconds(10), () -> {
            try {
                return indicesInOrder(resultIds) != null;
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }
        });
        List<CallbackReceiverServer.CapturedRequest> all = RECEIVER.requests();
        List<Integer> indices = indicesInOrder(resultIds);
        assertThat(indices).isNotNull();
        List<CallbackReceiverServer.CapturedRequest> matched = new java.util.ArrayList<>();
        for (int index : indices) {
            matched.add(all.get(index));
        }
        return matched;
    }

    private List<Integer> indicesInOrder(String... resultIds) throws Exception {
        List<CallbackReceiverServer.CapturedRequest> all = RECEIVER.requests();
        List<Integer> matched = new java.util.ArrayList<>();
        int from = 0;
        for (String resultId : resultIds) {
            boolean found = false;
            for (int i = from; i < all.size(); i++) {
                JsonNode body = objectMapper.readTree(all.get(i).body());
                if (body.has("resultId") && body.get("resultId").asText().equals(resultId)) {
                    matched.add(i);
                    from = i + 1;
                    found = true;
                    break;
                }
            }
            if (!found) {
                return null;
            }
        }
        return matched;
    }

    private long manualResult() {
        return insertResult(UUID.randomUUID(), "SUCCESS", "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY");
    }

    private String deliveryStatus(long seq) {
        return jdbcTemplate.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                String.class, seq);
    }

    private long successAttemptsFor(long seq) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ? AND status = 'SUCCESS'",
                Long.class, seq);
        return value == null ? 0 : value;
    }

    private long count(String table) {
        Long value = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return value == null ? 0 : value;
    }

    private long countWhere(String table, String condition) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + condition, Long.class);
        return value == null ? 0 : value;
    }

    private Map<String, Object> onlyClaim() {
        List<Map<String, Object>> claims = jdbcTemplate.queryForList(
                "SELECT ik.*, oa.login AS owner_login FROM idempotency_key ik"
                        + " JOIN owner_account oa ON oa.id = ik.owner_account_id"
                        + " WHERE ik.endpoint = 'RESULT_RELEASE'");
        assertThat(claims).hasSize(1);
        return claims.get(0);
    }

    private String ownerCookie() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> login = restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"owner\",\"password\":\"owner-password\"}", headers), String.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = login.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет cookie сессии владельца"));
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private ResponseEntity<String> release(String sessionCookie, String idempotencyKey, String resultIdsJson) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (sessionCookie != null) {
            headers.set(HttpHeaders.COOKIE, sessionCookie);
        }
        headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.postForEntity("/management/api/results/release",
                new HttpEntity<>("{\"resultIds\":" + resultIdsJson + "}", headers), String.class);
    }

    private static String key() {
        return "release-test-" + UUID.randomUUID();
    }

    private static String quoted(String value) {
        return "\"" + value + "\"";
    }
}
