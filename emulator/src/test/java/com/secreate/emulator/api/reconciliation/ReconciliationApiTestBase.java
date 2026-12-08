package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Общее окружение профильных проверок WP-03-09E: полный контекст эмулятора на
 * случайном порту против реальной PostgreSQL 16 (Testcontainers), только
 * собственная БД эмулятора. Автоматическая callback-доставка выключена
 * (CALLBACK_DISPATCH_ENABLED=false), чтобы планировщик не менял
 * delivery_status параллельно с проверками чтения. Контейнер стартует один раз
 * на JVM в static-блоке (паттерн ManagementApiTestBase); тестовые классы
 * изолируют данные друг от друга курсором maxResultSeq() и случайными UUID.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
public abstract class ReconciliationApiTestBase {

    protected static final String SERVICE_TOKEN = "secreate-local-service-token";
    protected static final String RESULTS_PATH = "/external-api/results";

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    protected ResponseEntity<String> getResults(String query, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set("X-Service-Token", token);
        }
        return restTemplate.exchange(RESULTS_PATH + query, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
    }

    protected JsonNode getResultsOk(String query) {
        ResponseEntity<String> response = getResults(query, SERVICE_TOKEN);
        assertThat(response.getStatusCode()).as("GET %s%s", RESULTS_PATH, query).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        return readJson(response);
    }

    protected JsonNode readJson(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody());
        } catch (Exception exception) {
            throw new IllegalStateException("Ответ не является JSON: " + response.getBody(), exception);
        }
    }

    protected static List<Long> sequencesOf(JsonNode body) {
        List<Long> sequences = new ArrayList<>();
        body.get("items").forEach(item -> sequences.add(item.get("sequence").asLong()));
        return sequences;
    }

    /** Курсор изоляции теста: все ранее зафиксированные результаты имеют seq <= базы. */
    protected long maxResultSeq() {
        Long value = jdbcTemplate.queryForObject("SELECT COALESCE(max(seq), 0) FROM result", Long.class);
        return value == null ? 0 : value;
    }

    protected long tableCount(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    protected Map<Long, String> deliveryStatuses() {
        Map<Long, String> statuses = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT seq, delivery_status FROM result ORDER BY seq",
                rs -> {
                    statuses.put(rs.getLong("seq"), rs.getString("delivery_status"));
                });
        return statuses;
    }

    protected long insertTask(UUID businessTaskId) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status)
                        VALUES (?, ?, 'Описание задания сверки', now(), 'EXECUTION_SUCCEEDED')
                        RETURNING id
                        """,
                Long.class, businessTaskId, "Задание сверки " + businessTaskId);
    }

    protected long insertOperation(UUID operationId, long taskId, OffsetDateTime receivedAt,
                                   UUID correlationId) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome,
                                                        active_preset, correlation_id)
                        VALUES (?, ?, ?, 'ACCEPTED', 'NORMAL', ?)
                        RETURNING id
                        """,
                Long.class, operationId, taskId, receivedAt, correlationId);
    }

    /**
     * Результат с полным набором состояний: source EXECUTION требует исходную
     * операцию, CORRECTED — владельца из seed V3 и отсутствие операции
     * (ограничения result_source_origin_chk/result_source_owner_chk).
     */
    protected long insertResult(UUID resultId, long taskId, Long originOperationId, String source, String outcome,
                                String deliveryMode, String deliveryStatus, OffsetDateTime occurredAt,
                                OffsetDateTime createdAt, UUID correlationId) {
        String payloadJson = "SUCCESS".equals(outcome) ? "{\"processed\":true}" : null;
        return insertResult(resultId, taskId, originOperationId, source, outcome, payloadJson, deliveryMode,
                deliveryStatus, occurredAt, createdAt, correlationId);
    }

    protected long insertResult(UUID resultId, long taskId, Long originOperationId, String source, String outcome,
                                String payloadJson, String deliveryMode, String deliveryStatus,
                                OffsetDateTime occurredAt, OffsetDateTime createdAt, UUID correlationId) {
        Long ownerAccountId = "CORRECTED".equals(source) ? ownerAccountId() : null;
        String errorMessage = "FAILURE".equals(outcome) ? "Имитация ошибки бизнес-исполнения" : null;
        OffsetDateTime scheduledAt = "SCHEDULED_DELAY".equals(deliveryStatus) ? createdAt.plusSeconds(10) : null;
        return jdbcTemplate.queryForObject("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            correlation_id, delivery_mode, delivery_status,
                                            scheduled_delivery_at, created_by_owner_account_id)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, 'NORMAL', ?, ?, ?, ?, ?)
                        RETURNING seq
                        """,
                Long.class, resultId, taskId, originOperationId, source, outcome, payloadJson, errorMessage,
                occurredAt, createdAt, correlationId, deliveryMode, deliveryStatus, scheduledAt, ownerAccountId);
    }

    protected long ownerAccountId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM owner_account WHERE login = 'owner'", Long.class);
        if (id == null) {
            throw new IllegalStateException("Демонстрационный владелец seed V3 не найден");
        }
        return id;
    }

    protected ResponseEntity<String> loginOwner() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"owner\",\"password\":\"owner-password\"}", headers), String.class);
    }

    protected static String sessionCookieValue(ResponseEntity<?> response) {
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).as("Set-Cookie заголовки").isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет Set-Cookie EMULATOR_OWNER_SESSION"));
        String valuePart = cookie.substring("EMULATOR_OWNER_SESSION=".length());
        int delimiter = valuePart.indexOf(';');
        return delimiter >= 0 ? valuePart.substring(0, delimiter) : valuePart;
    }

    protected static void assertNoStackTrace(String body) {
        assertThat(body)
                .doesNotContain("\"trace\"")
                .doesNotContain("Exception")
                .doesNotContain("at com.secreate");
    }
}
