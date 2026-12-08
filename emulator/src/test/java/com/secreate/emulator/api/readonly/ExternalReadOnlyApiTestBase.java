package com.secreate.emulator.api.readonly;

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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Общее окружение профильных проверок WP-04-04: полный контекст эмулятора на
 * случайном порту против реальной PostgreSQL 16 (Testcontainers) — только
 * собственная БД эмулятора; основной backend не запускается и не требуется.
 * Автоматическая callback-доставка выключена (CALLBACK_DISPATCH_ENABLED=false),
 * чтобы планировщик не менял delivery_status параллельно с проверками чтения.
 * Контейнер стартует один раз на JVM в static-блоке (паттерн
 * ReconciliationApiTestBase); тестовые классы изолируют данные случайными
 * UUID и сверкой с прямыми SQL-запросами.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
public abstract class ExternalReadOnlyApiTestBase {

    protected static final String SERVICE_TOKEN = "secreate-local-service-token";
    protected static final String TOKEN_HEADER = "X-Service-Token";
    protected static final String OWNER_LOGIN = "owner";
    protected static final String OWNER_PASSWORD = "owner-password";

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

    protected ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set(TOKEN_HEADER, token);
        }
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    protected ResponseEntity<String> exchange(String path, HttpMethod method, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.set(TOKEN_HEADER, token);
        }
        return restTemplate.exchange(path, method, new HttpEntity<>(headers), String.class);
    }

    protected JsonNode getOk(String path) {
        ResponseEntity<String> response = get(path, SERVICE_TOKEN);
        assertThat(response.getStatusCode()).as("GET %s", path).isEqualTo(HttpStatus.OK);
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

    protected ResponseEntity<String> loginOwner() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"" + OWNER_LOGIN + "\",\"password\":\"" + OWNER_PASSWORD + "\"}",
                        headers),
                String.class);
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

    protected long tableCount(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    protected long ownerAccountId() {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM owner_account WHERE login = '" + OWNER_LOGIN + "'", Long.class);
        if (id == null) {
            throw new IllegalStateException("Демонстрационный владелец seed V3 не найден");
        }
        return id;
    }

    protected long insertTask(UUID businessTaskId, String title, String status, OffsetDateTime createdAt) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status)
                        VALUES (?, ?, ?, ?, ?)
                        RETURNING id
                        """,
                Long.class, businessTaskId, title, "Описание задания «" + title + "»", createdAt, status);
    }

    protected long insertOperation(UUID operationId, long taskId, String outcome, OffsetDateTime receivedAt,
                                   UUID correlationId) {
        String errorCode = switch (outcome) {
            case "ACCEPTED" -> null;
            case "TEMPORARY_ERROR" -> "TEMPORARILY_UNAVAILABLE";
            case "PERMANENT_REJECTION" -> "CONTENT_REJECTED";
            default -> throw new IllegalArgumentException(outcome);
        };
        String errorMessage = switch (outcome) {
            case "ACCEPTED" -> null;
            case "TEMPORARY_ERROR" -> "Внешний сервис временно недоступен";
            case "PERMANENT_REJECTION" -> "Некорректное содержимое задания";
            default -> throw new IllegalArgumentException(outcome);
        };
        return jdbcTemplate.queryForObject("""
                        INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, error_code,
                                                        error_message, active_preset, correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, 'NORMAL', ?)
                        RETURNING id
                        """,
                Long.class, operationId, taskId, receivedAt, outcome, errorCode, errorMessage, correlationId);
    }

    protected long insertExecution(long taskId, long triggerOperationId, OffsetDateTime startedAt,
                                   OffsetDateTime completedAt, String outcome) {
        String failureReason = "SUCCESS".equals(outcome) ? null : "Имитация ошибки бизнес-исполнения";
        return jdbcTemplate.queryForObject("""
                        INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome,
                                               failure_reason)
                        VALUES (?, ?, ?, ?, ?, ?)
                        RETURNING id
                        """,
                Long.class, taskId, triggerOperationId, startedAt, completedAt, outcome, failureReason);
    }

    protected long insertResult(UUID resultId, long taskId, Long originOperationId, String outcome,
                                String deliveryStatus, OffsetDateTime occurredAt, OffsetDateTime createdAt) {
        String payload = "SUCCESS".equals(outcome) ? "{\"processed\":true}" : null;
        String errorMessage = "FAILURE".equals(outcome) ? "Имитация ошибки бизнес-исполнения" : null;
        OffsetDateTime scheduledAt = "SCHEDULED_DELAY".equals(deliveryStatus) ? createdAt.plusSeconds(10) : null;
        return jdbcTemplate.queryForObject("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            delivery_mode, delivery_status, scheduled_delivery_at)
                        VALUES (?, ?, ?, 'EXECUTION', ?, ?::jsonb, ?, ?, ?, 'NORMAL', 'AUTOMATIC', ?, ?)
                        RETURNING seq
                        """,
                Long.class, resultId, taskId, originOperationId, outcome, payload, errorMessage,
                occurredAt, createdAt, deliveryStatus, scheduledAt);
    }

    protected long insertCorrectedResult(UUID resultId, long taskId, String outcome, String deliveryStatus,
                                         OffsetDateTime occurredAt, OffsetDateTime createdAt) {
        String payload = "SUCCESS".equals(outcome) ? "{\"corrected\":true}" : null;
        String errorMessage = "FAILURE".equals(outcome) ? "Исправленная ошибка" : null;
        OffsetDateTime scheduledAt = "SCHEDULED_DELAY".equals(deliveryStatus) ? createdAt.plusSeconds(10) : null;
        return jdbcTemplate.queryForObject("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            created_by_owner_account_id, delivery_mode, delivery_status,
                                            scheduled_delivery_at)
                        VALUES (?, ?, NULL, 'CORRECTED', ?, ?::jsonb, ?, ?, ?, 'NORMAL', ?, 'AUTOMATIC', ?, ?)
                        RETURNING seq
                        """,
                Long.class, resultId, taskId, outcome, payload, errorMessage, occurredAt, createdAt,
                ownerAccountId(), deliveryStatus, scheduledAt);
    }

    protected long insertCommand(String kind, String orderedIdsJson, Long ownerAccountId, String preset) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO delivery_command (kind, ordered_result_ids, created_at,
                                                      created_by_owner_account_id, preset_at_command)
                        VALUES (?, ?::jsonb, now(), ?, ?)
                        RETURNING id
                        """,
                Long.class, kind, orderedIdsJson, ownerAccountId, preset);
    }

    protected void insertAttempt(long commandId, int position, long resultSeq, String status,
                                 OffsetDateTime startedAt, OffsetDateTime finishedAt,
                                 Integer httpStatus, String errorMessage) {
        jdbcTemplate.update("""
                        INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq,
                                                      status, started_at, finished_at, http_status, error_message)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                commandId, position, resultSeq, status, startedAt, finishedAt, httpStatus, errorMessage);
    }

    /**
     * Запись внешнего аудита с явным временем (детерминированные сортировки).
     * Ссылки подчиняются CHECK схемы V4: результат обязателен для
     * CORRECTED_RESULT_CREATED и RESULT_DELIVERED, команда — для
     * RESULTS_RELEASED и RESULT_DELIVERED.
     */
    protected long insertAudit(String action, String actorKind, Long ownerAccountId, String presetAtAction,
                               String presetTo, Long resultSeq, Long commandId, String detailsJson,
                               OffsetDateTime occurredAt) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, preset_to, result_seq, delivery_command_id,
                                                    details)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                        RETURNING id
                        """,
                Long.class, occurredAt, action, actorKind, ownerAccountId, presetAtAction, presetTo,
                resultSeq, commandId, detailsJson);
    }

    protected static void assertNoStackTrace(String body) {
        assertThat(body)
                .doesNotContain("\"trace\"")
                .doesNotContain("Exception")
                .doesNotContain("at com.secreate");
    }
}
