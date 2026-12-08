package com.secreate.backend.integration.results;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сквозные HTTP-проверки POST /api/integration/results в полном контексте
 * приложения (WP-03-07): сервисная аутентификация X-Service-Token, отказ
 * анонима без изменения бизнес-состояния с безопасной записью UNAUTHENTICATED
 * и без сохранения секрета, отказ внутренней роли без записи, приём результата
 * и безопасные записи входящих ошибок по реальному HTTP. Приложение поднято
 * на случайном порту (server.port=0), PostgreSQL 16 — Testcontainers.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "secreate.delivery.service-token=test-wave3b-service-token",
                "secreate.delivery.scheduler-initial-delay=PT30S"
        })
class IntegrationResultsApiTest {

    private static final String RESULTS_PATH = "/api/integration/results";
    private static final String VALID_TOKEN = "test-wave3b-service-token";
    private static final String WRONG_TOKEN = "wrong-token-never-persisted";

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void applicationProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void validServiceTokenAcceptsResultOverHttp() {
        UUID initiatorId = insertUser("api-success-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");

        ResponseEntity<String> response = post(successMessage(UUID.randomUUID(), taskId), VALID_TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody()).contains("\"receivedAt\":");

        Long stored = jdbc.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, taskId);
        assertThat(stored).isEqualTo(1);
        String source = jdbc.queryForObject(
                "SELECT source FROM received_results WHERE business_task_id = ?", String.class, taskId);
        assertThat(source).isEqualTo("CALLBACK");
        String queueState = jdbc.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?", String.class, taskId);
        assertThat(queueState).isEqualTo("PROCESSING_COMPLETED");
    }

    @Test
    void missingTokenIsUnauthorizedRecordedAsUnauthenticatedWithoutBusinessStateChange() {
        UUID initiatorId = insertUser("api-missing-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        StateSnapshot before = snapshotState();

        ResponseEntity<String> response = post(successMessage(UUID.randomUUID(), taskId), null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getBody()).contains("\"status\":401", "\"code\":\"UNAUTHORIZED\"");
        assertThat(response.getBody()).doesNotContain("Exception", "stackTrace");
        // Бизнес-состояние не изменилось; добавилась ровно одна запись UNAUTHENTICATED.
        assertThat(snapshotState()).isEqualTo(before.plusInboundErrors(1));
        assertUnauthenticatedErrorRecorded();
        assertThat(queueState(taskId)).isEqualTo("PENDING_RESULT");
    }

    @Test
    void wrongTokenIsUnauthorizedAndNeverPersisted() {
        UUID initiatorId = insertUser("api-wrong-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        StateSnapshot before = snapshotState();

        ResponseEntity<String> response = post(successMessage(UUID.randomUUID(), taskId), WRONG_TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getBody()).doesNotContain(WRONG_TOKEN);
        assertThat(snapshotState()).isEqualTo(before.plusInboundErrors(1));
        assertUnauthenticatedErrorRecorded();
        // Секрет не попал ни в один журнал, включая запись входящей ошибки.
        Long leaked = jdbc.queryForObject(
                "SELECT count(*) FROM inbound_errors WHERE diagnostic LIKE ? OR sanitized_payload::text LIKE ?",
                Long.class, "%" + WRONG_TOKEN + "%", "%" + WRONG_TOKEN + "%");
        assertThat(leaked).isZero();
        assertThat(queueState(taskId)).isEqualTo("PENDING_RESULT");
    }

    /** Последняя запись реестра — UNAUTHENTICATED без идентификаторов, тела и секретов. */
    private void assertUnauthenticatedErrorRecorded() {
        var rows = jdbc.queryForList(
                "SELECT error_class, diagnostic, sanitized_payload::text AS sanitized, auth_passed, status,"
                        + " business_task_id, result_id, operation_id FROM inbound_errors"
                        + " WHERE error_class = 'UNAUTHENTICATED' ORDER BY id DESC LIMIT 1");
        assertThat(rows).hasSize(1);
        var row = rows.get(0);
        assertThat(row.get("auth_passed")).isEqualTo(false);
        assertThat(row.get("status")).isEqualTo("OPEN");
        assertThat((String) row.get("sanitized")).isEqualTo("{}");
        assertThat((String) row.get("diagnostic")).doesNotContain("Exception", "Token", "token");
        assertThat(row.get("business_task_id")).isNull();
        assertThat(row.get("result_id")).isNull();
        assertThat(row.get("operation_id")).isNull();
    }

    @Test
    void internalSessionWithoutTokenIsForbiddenAndUntouched() {
        UUID initiatorId = insertUser("api-session-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        String session = login("operator", "operator-password");
        StateSnapshot before = snapshotState();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, "SECREATE_SESSION=" + session);
        ResponseEntity<String> response = restTemplate.exchange(RESULTS_PATH, HttpMethod.POST,
                new HttpEntity<>(successMessage(UUID.randomUUID(), taskId), headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getBody()).contains("\"code\":\"FORBIDDEN\"");
        assertThat(snapshotState()).isEqualTo(before);
    }

    @Test
    void wrongTokenWithInternalSessionKeepsSessionDenial() {
        String session = login("operator", "operator-password");
        StateSnapshot before = snapshotState();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Service-Token", WRONG_TOKEN);
        headers.add(HttpHeaders.COOKIE, "SECREATE_SESSION=" + session);
        ResponseEntity<String> response = restTemplate.exchange(RESULTS_PATH, HttpMethod.POST,
                new HttpEntity<>(successMessage(UUID.randomUUID(), UUID.randomUUID()), headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(snapshotState()).isEqualTo(before);
    }

    @Test
    void validServiceTokenWinsOverInternalSession() {
        UUID initiatorId = insertUser("api-both-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        String session = login("initiator", "initiator-password");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Service-Token", VALID_TOKEN);
        headers.add(HttpHeaders.COOKIE, "SECREATE_SESSION=" + session);
        ResponseEntity<String> response = restTemplate.exchange(RESULTS_PATH, HttpMethod.POST,
                new HttpEntity<>(successMessage(UUID.randomUUID(), taskId), headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(countResults(taskId)).isEqualTo(1);
    }

    @Test
    void authenticatedMalformedPayloadIsRecordedOverHttp() {
        UUID initiatorId = insertUser("api-malformed-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        StateSnapshot before = snapshotState();

        ResponseEntity<String> response = post("{broken", VALID_TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).contains("\"code\":\"VALIDATION_ERROR\"");
        Long errors = jdbc.queryForObject(
                "SELECT count(*) FROM inbound_errors WHERE error_class = 'MALFORMED_PAYLOAD'"
                        + " AND auth_passed = true AND status = 'OPEN'", Long.class);
        assertThat(errors).isGreaterThanOrEqualTo(1);
        assertThat(countResults(taskId)).isZero();
        assertThat(snapshotState().receivedResults()).isEqualTo(before.receivedResults());
    }

    @Test
    void authenticatedUnknownTaskIsRecordedOverHttp() {
        StateSnapshot before = snapshotState();
        UUID unknownTaskId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();

        ResponseEntity<String> response = post(successMessage(resultId, unknownTaskId), VALID_TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).contains("\"code\":\"CONFLICT\"");
        Long errors = jdbc.queryForObject(
                "SELECT count(*) FROM inbound_errors WHERE error_class = 'UNKNOWN_BUSINESS_TASK'"
                        + " AND business_task_id = ? AND result_id = ? AND auth_passed = true",
                Long.class, unknownTaskId, resultId);
        assertThat(errors).isEqualTo(1);
        assertThat(snapshotState().receivedResults()).isEqualTo(before.receivedResults());
    }

    private ResponseEntity<String> post(String body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.add("X-Service-Token", token);
        }
        return restTemplate.exchange(RESULTS_PATH, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private String login(String login, String password) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = restTemplate.exchange("/api/auth/login", HttpMethod.POST,
                new HttpEntity<>("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}", headers),
                String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        String setCookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        return setCookie.split(";", 2)[0].substring("SECREATE_SESSION=".length());
    }

    private UUID insertUser(String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', ?, true, ?)",
                id, login, "Тестовый инициатор " + login,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    private UUID insertTask(UUID initiatorId, String exchangeState) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, 'HTTP-проверка результата', 'Описание', ?)",
                businessTaskId, initiatorId, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, ?, NULL, 1, ?)",
                businessTaskId, exchangeState, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }

    private String successMessage(UUID resultId, UUID businessTaskId) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"via\":\"http\"},"
                + "\"occurredAt\":\"" + OffsetDateTime.now(ZoneOffset.UTC) + "\",\"sequence\":"
                + (100 + Math.abs(resultId.hashCode() % 1000)) + "}";
    }

    private Long countResults(UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, businessTaskId);
    }

    private String queueState(UUID businessTaskId) {
        return jdbc.queryForObject("SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId);
    }

    private StateSnapshot snapshotState() {
        return new StateSnapshot(
                jdbc.queryForObject("SELECT count(*) FROM received_results", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM inbound_errors", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM task_history", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM tasks", Long.class),
                jdbc.queryForObject("SELECT count(*) FROM manual_closures", Long.class));
    }

    private record StateSnapshot(long receivedResults, long inboundErrors, long taskHistory,
                                 long tasks, long manualClosures) {

        StateSnapshot plusInboundErrors(long delta) {
            return new StateSnapshot(receivedResults, inboundErrors + delta, taskHistory, tasks, manualClosures);
        }
    }
}
