package com.secreate.emulator.callback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Перезапуск эмулятора не теряет очередь доставки и журналы: результат,
 * ожидающий доставки при остановке, доставляется следующим запуском после
 * временной недоступности основного backend; неуспешные попытки сохранены.
 * Сохранённый ответ ручной release переживает перезапуск: повтор с тем же
 * Idempotency-Key и телом возвращает прежний результат без новой доставки.
 * Приложение стартует на поддерживаемом случайном порту server.port=0.
 */
@Testcontainers
class CallbackDispatchRestartTest {

    private static final String SERVICE_TOKEN = "secreate-local-service-token";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @Test
    void pendingDeliveryAndReleaseKeySurviveRestart() throws Exception {
        CallbackReceiverServer receiver = CallbackReceiverServer.start();
        try {
            ObjectMapper mapper = new ObjectMapper();
            UUID businessTaskId = UUID.randomUUID();
            UUID operationId = UUID.randomUUID();
            UUID correlationId = UUID.randomUUID();
            UUID manualResultId = UUID.randomUUID();
            String releaseKey = "release-restart-" + UUID.randomUUID();
            String releaseBody = null;
            String releaseResponse = null;

            receiver.respondStatus(503);
            ConfigurableApplicationContext first = start(receiver.baseUrl());
            try {
                submit(port(first), mapper, businessTaskId, operationId, correlationId);
                await(() -> failureAttempts(first.getBean(JdbcTemplate.class)) > 0,
                        "неуспешная попытка до перезапуска");
            } finally {
                first.close();
            }

            receiver.respondStatus(202);
            ConfigurableApplicationContext second = start(receiver.baseUrl());
            try {
                JdbcTemplate jdbc = second.getBean(JdbcTemplate.class);
                await(() -> "DELIVERED".equals(deliveryStatus(jdbc, businessTaskId)),
                        "доставка после перезапуска");
                assertThat(receiver.requests()).isNotEmpty();
                assertThat(failureAttempts(jdbc)).isGreaterThan(0);
                assertThat(successAttempts(jdbc)).isGreaterThan(0);

                long manualSeq = insertManualResult(jdbc, manualResultId);
                String cookie = login(port(second), mapper);
                releaseBody = "{\"resultIds\":[\"" + manualResultId + "\"]}";
                ResponseEntity<String> release = release(port(second), mapper, cookie, releaseKey, releaseBody);
                assertThat(release.getStatusCode().value()).isEqualTo(200);
                releaseResponse = release.getBody();
                assertThat(releaseResponse).isNotNull();
                assertThat(deliveryStatusBySeq(jdbc, manualSeq)).isEqualTo("DELIVERED");
                int deliveriesBeforeRestart = receiver.requests().size();

                ConfigurableApplicationContext third = start(receiver.baseUrl());
                try {
                    String cookieAfterRestart = login(port(third), mapper);
                    ResponseEntity<String> replay = release(port(third), mapper, cookieAfterRestart,
                            releaseKey, releaseBody);
                    assertThat(replay.getStatusCode().value()).isEqualTo(200);
                    assertThat(replay.getBody()).isEqualTo(releaseResponse);
                    assertThat(receiver.requests()).hasSize(deliveriesBeforeRestart);

                    JdbcTemplate jdbcThird = third.getBean(JdbcTemplate.class);
                    Long commands = jdbcThird.queryForObject(
                            "SELECT count(*) FROM delivery_command WHERE kind = 'MANUAL'", Long.class);
                    assertThat(commands).isEqualTo(1);
                    Long claims = jdbcThird.queryForObject(
                            "SELECT count(*) FROM idempotency_key WHERE endpoint = 'RESULT_RELEASE'", Long.class);
                    assertThat(claims).isEqualTo(1);
                } finally {
                    third.close();
                }
            } finally {
                second.close();
            }
        } finally {
            receiver.close();
        }
    }

    private static ConfigurableApplicationContext start(String mainBackendBaseUrl) {
        return new SpringApplicationBuilder(com.secreate.emulator.EmulatorApplication.class)
                .web(WebApplicationType.SERVLET)
                // server.port=0 — поддерживаемое свойство случайного порта; через
                // defaultProperties оно проигрывает application.yml, поэтому порт
                // задаётся property source с наивысшим приоритетом.
                .initializers(context -> org.springframework.boot.test.util.TestPropertyValues
                        .of("server.port=0")
                        .applyTo(context))
                .properties(Map.of(
                        "EMULATOR_DB_URL", POSTGRES.getJdbcUrl(),
                        "EMULATOR_DB_USERNAME", POSTGRES.getUsername(),
                        "EMULATOR_DB_PASSWORD", POSTGRES.getPassword(),
                        "MAIN_BACKEND_BASE_URL", mainBackendBaseUrl,
                        "CALLBACK_DISPATCH_INTERVAL_MS", "200",
                        "CALLBACK_READ_TIMEOUT_MS", "1500"))
                .run();
    }

    private static String port(ConfigurableApplicationContext context) {
        return context.getEnvironment().getProperty("local.server.port");
    }

    private static void submit(String port, ObjectMapper mapper, UUID businessTaskId, UUID operationId,
                               UUID correlationId) throws Exception {
        Map<String, Object> body = Map.of(
                "businessTaskId", businessTaskId.toString(),
                "operationId", operationId.toString(),
                "title", "Название",
                "description", "Описание",
                "correlationId", correlationId.toString());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/external-api/tasks",
                new HttpEntity<>(mapper.writeValueAsString(body), headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
    }

    private static String login(String port, ObjectMapper mapper) throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("login", "owner");
        body.put("password", "owner-password");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/auth/login",
                new HttpEntity<>(body.toString(), headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет cookie сессии владельца"));
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static ResponseEntity<String> release(String port, ObjectMapper mapper, String sessionCookie,
                                                  String idempotencyKey, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, sessionCookie);
        headers.set("Idempotency-Key", idempotencyKey);
        return new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/results/release",
                new HttpEntity<>(body, headers), String.class);
    }

    private static long insertManualResult(JdbcTemplate jdbc, UUID resultId) {
        UUID businessTaskId = UUID.randomUUID();
        jdbc.update("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status,
                                                   temporary_failure_count)
                        VALUES (?, 'Название', 'Описание', now(), 'EXECUTION_SUCCEEDED', 0)
                        """,
                businessTaskId);
        return jdbc.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            correlation_id, delivery_mode, delivery_status, scheduled_delivery_at)
                        VALUES (?, (SELECT id FROM external_task WHERE business_task_id = ?), NULL, 'EXECUTION',
                                'SUCCESS', '{"processed":true}', NULL, now(), now(), 'MANUAL_RESULT_DELIVERY',
                                NULL, 'MANUAL', 'PENDING', NULL)
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                resultId, businessTaskId).get(0);
    }

    private static String deliveryStatus(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject("""
                        SELECT r.delivery_status FROM result r
                        JOIN external_task t ON t.id = r.task_id WHERE t.business_task_id = ?
                        """,
                String.class, businessTaskId);
    }

    private static String deliveryStatusBySeq(JdbcTemplate jdbc, long seq) {
        return jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?", String.class, seq);
    }

    private static long failureAttempts(JdbcTemplate jdbc) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE status = 'FAILURE'", Long.class);
        return count == null ? 0 : count;
    }

    private static long successAttempts(JdbcTemplate jdbc) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE status = 'SUCCESS'", Long.class);
        return count == null ? 0 : count;
    }

    private static void await(Condition condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.check()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Таймаут ожидания: " + description);
    }

    @FunctionalInterface
    private interface Condition {
        boolean check();
    }
}
