package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.callback.CallbackReceiverServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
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
 * Перезапуск эмулятора не теряет исправленный результат и его сопровождение:
 * запись result (source = CORRECTED), журналы аудита, резерв Idempotency-Key и
 * ссылка внешнего задания на актуальный результат сохраняются в PostgreSQL;
 * повтор создания с тем же ключом после перезапуска возвращает сохранённый
 * ответ без второй записи, а ожидавший ручной доставки результат доставляется
 * существующим release уже следующим запуском. Приложение стартует на
 * поддерживаемом случайном порту server.port=0.
 */
@Testcontainers
class CorrectedResultRestartTest {

    private static final String SERVICE_TOKEN = "secreate-local-service-token";
    private static final String CORRECTED_BODY = "{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
            + "\"occurredAt\":\"2026-01-05T10:15:30Z\"}";

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @Test
    void correctedResultKeyAndAuditSurviveRestart() throws Exception {
        CallbackReceiverServer receiver = CallbackReceiverServer.start();
        try {
            ObjectMapper mapper = new ObjectMapper();
            UUID businessTaskId = UUID.randomUUID();
            String createKey = "corrected-restart-" + UUID.randomUUID();
            String createdResponse;
            String correctedId;
            long correctedSeq;

            ConfigurableApplicationContext first = start(receiver.baseUrl());
            try {
                submit(port(first), mapper, businessTaskId, UUID.randomUUID());
                String cookie = login(port(first), mapper);
                putScenario(port(first), cookie, "MANUAL_RESULT_DELIVERY");
                ResponseEntity<String> created = create(port(first), cookie, createKey, businessTaskId,
                        CORRECTED_BODY);
                assertThat(created.getStatusCode().value()).isEqualTo(201);
                createdResponse = created.getBody();
                JsonNode body = mapper.readTree(createdResponse);
                correctedId = body.get("resultId").asText();
                correctedSeq = body.get("sequence").asLong();
            } finally {
                first.close();
            }

            ConfigurableApplicationContext second = start(receiver.baseUrl());
            try {
                JdbcTemplate jdbc = second.getBean(JdbcTemplate.class);
                // Журналы и ссылки пережили перезапуск.
                Map<String, Object> row = jdbc.queryForMap("SELECT * FROM result WHERE seq = ?", correctedSeq);
                assertThat(row.get("source")).isEqualTo("CORRECTED");
                assertThat(row.get("delivery_mode")).isEqualTo("MANUAL");
                assertThat(row.get("delivery_status")).isEqualTo("PENDING");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM execution", Long.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject(
                        "SELECT latest_result_seq FROM external_task WHERE business_task_id = ?",
                        Long.class, businessTaskId)).isEqualTo(correctedSeq);
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM external_audit WHERE action = 'CORRECTED_RESULT_CREATED'",
                        Long.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM external_audit WHERE action = 'SCENARIO_CHANGED'",
                        Long.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM idempotency_key WHERE endpoint = 'RESULT_CREATE'",
                        Long.class)).isEqualTo(1);

                // Повтор ключа после перезапуска: сохранённый ответ без второй записи.
                String cookieAfterRestart = login(port(second), mapper);
                ResponseEntity<String> replay = create(port(second), cookieAfterRestart, createKey,
                        businessTaskId, CORRECTED_BODY);
                assertThat(replay.getStatusCode().value()).isEqualTo(201);
                assertThat(replay.getBody()).isEqualTo(createdResponse);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM result", Long.class)).isEqualTo(2);
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM external_audit WHERE action = 'CORRECTED_RESULT_CREATED'",
                        Long.class)).isEqualTo(1);

                // Read-only аудит консоли доступен сразу после перезапуска.
                ResponseEntity<String> audit = get(port(second), cookieAfterRestart,
                        "/management/api/audit?action=CORRECTED_RESULT_CREATED");
                assertThat(audit.getStatusCode().value()).isEqualTo(200);
                JsonNode auditPage = mapper.readTree(audit.getBody());
                assertThat(auditPage.get("totalElements").asLong()).isEqualTo(1);
                assertThat(auditPage.get("content").get(0).get("resultIds").get(0).asText())
                        .isEqualTo(correctedId);

                // Ожидавший ручной доставки результат доставляется существующим release.
                ResponseEntity<String> release = release(port(second), cookieAfterRestart,
                        "release-restart-" + UUID.randomUUID(), "[\"" + correctedId + "\"]");
                assertThat(release.getStatusCode().value()).isEqualTo(200);
                await(() -> "DELIVERED".equals(jdbc.queryForObject(
                                "SELECT delivery_status FROM result WHERE seq = ?", String.class, correctedSeq)),
                        "ручная доставка после перезапуска");
                JsonNode delivered = null;
                for (CallbackReceiverServer.CapturedRequest request : receiver.requests()) {
                    JsonNode message = mapper.readTree(request.body());
                    if (correctedId.equals(message.path("resultId").asText())) {
                        delivered = message;
                    }
                }
                assertThat(delivered).as("callback исправленного результата после перезапуска").isNotNull();
                assertThat(delivered.get("source").asText()).isEqualTo("CORRECTED");
                assertThat(delivered.get("operationId").isNull()).isTrue();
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

    private static void submit(String port, ObjectMapper mapper, UUID businessTaskId, UUID operationId)
            throws Exception {
        Map<String, Object> body = Map.of(
                "businessTaskId", businessTaskId.toString(),
                "operationId", operationId.toString(),
                "title", "Название",
                "description", "Описание");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/external-api/tasks",
                new HttpEntity<>(mapper.writeValueAsString(body), headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
    }

    private static String login(String port, ObjectMapper mapper) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"owner\",\"password\":\"owner-password\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет cookie сессии владельца"));
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static void putScenario(String port, String cookie, String preset) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> response = new RestTemplate().exchange(
                "http://localhost:" + port + "/management/api/scenario", HttpMethod.PUT,
                new HttpEntity<>("{\"scenario\":\"" + preset + "\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
    }

    private static ResponseEntity<String> create(String port, String cookie, String key, UUID businessTaskId,
                                                 String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set("Idempotency-Key", key);
        return new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/tasks/" + businessTaskId + "/results",
                new HttpEntity<>(body, headers), String.class);
    }

    private static ResponseEntity<String> get(String port, String cookie, String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, cookie);
        return new RestTemplate().exchange("http://localhost:" + port + path, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
    }

    private static ResponseEntity<String> release(String port, String cookie, String key, String resultIdsJson) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set("Idempotency-Key", key);
        return new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/results/release",
                new HttpEntity<>("{\"resultIds\":" + resultIdsJson + "}", headers), String.class);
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