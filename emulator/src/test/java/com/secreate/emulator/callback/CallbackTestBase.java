package com.secreate.emulator.callback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Общее окружение профильных проверок callback-контура и ручного release:
 * полный контекст эмулятора на случайном порту против реальной PostgreSQL 16
 * (Testcontainers, один контейнер на JVM) и независимый HTTP-получатель
 * основного backend на случайном порту. Контейнер БД стартует один раз в
 * static-блоке — тот же паттерн, что и в ManagementApiTestBase.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
public abstract class CallbackTestBase {

    public static final String SERVICE_TOKEN = "secreate-local-service-token";
    static final String TASKS_URL = "/external-api/tasks";

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    public static final CallbackReceiverServer RECEIVER = startReceiver();

    static {
        POSTGRES.start();
    }

    private static CallbackReceiverServer startReceiver() {
        try {
            return CallbackReceiverServer.start();
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Не удалось запустить HTTP-получатель callback", exception);
        }
    }

    @DynamicPropertySource
    static void emulatorEnvironment(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
        registry.add("MAIN_BACKEND_BASE_URL", RECEIVER::baseUrl);
        registry.add("CALLBACK_DISPATCH_INTERVAL_MS", () -> "200");
        registry.add("CALLBACK_READ_TIMEOUT_MS", () -> "1500");
    }

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    @BeforeEach
    void resetCallbackReceiver() {
        RECEIVER.reset();
    }

    /**
     * Чистые журналы между тестами: общий контейнер БД и кэшированный контекст
     * разделяются всеми тестами класса, а счётные проверки опираются на
     * фикстуры теста. Учётная запись владельца и singleton пресета сохраняются.
     */
    @BeforeEach
    void cleanEmulatorJournals() {
        jdbcTemplate.update("DELETE FROM idempotency_key");
        jdbcTemplate.update("DELETE FROM external_audit");
        jdbcTemplate.update("DELETE FROM delivery_attempt");
        jdbcTemplate.update("DELETE FROM delivery_command");
        jdbcTemplate.update("DELETE FROM result");
        jdbcTemplate.update("DELETE FROM execution");
        jdbcTemplate.update("DELETE FROM incoming_operation");
        jdbcTemplate.update("DELETE FROM external_task");
        jdbcTemplate.update("UPDATE scenario_state SET active_preset = 'NORMAL', updated_by_owner_account_id = NULL "
                + "WHERE id = 1");
    }

    protected static void awaitUntil(String description, Duration timeout, ThrowingCondition condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        AssertionError lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                if (condition.check()) {
                    return;
                }
            } catch (AssertionError error) {
                lastError = error;
            } catch (Exception exception) {
                throw new AssertionError("Ожидание '" + description + "' завершилось ошибкой", exception);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (lastError != null) {
            throw new AssertionError("Таймаут ожидания: " + description, lastError);
        }
        throw new AssertionError("Таймаут ожидания: " + description);
    }

    /** Приём задания по внешнему API (пресет NORMAL): задание, операция, исполнение и PENDING-результат. */
    protected SubmittedTask submitTask() {
        return submitTask(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }

    protected SubmittedTask submitTask(UUID businessTaskId, UUID operationId, UUID correlationId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        ObjectNode body = objectMapper.createObjectNode();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", operationId.toString());
        body.put("title", "Название");
        body.put("description", "Описание");
        body.put("correlationId", correlationId.toString());
        ResponseEntity<String> response = restTemplate.postForEntity(
                TASKS_URL, new HttpEntity<>(body.toString(), headers), String.class);
        if (response.getStatusCode().value() != 202) {
            throw new AssertionError("Приём задания не подтверждён: " + response.getStatusCode() + " "
                    + response.getBody());
        }
        return new SubmittedTask(businessTaskId, operationId, correlationId);
    }

    /** Прямая вставка внешнего задания для фикстур результатов. */
    protected void insertTask(UUID businessTaskId) {
        jdbcTemplate.update("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status,
                                                   temporary_failure_count)
                        VALUES (?, 'Название', 'Описание', now(), 'EXECUTION_SUCCEEDED', 0)
                        ON CONFLICT (business_task_id) DO NOTHING
                        """,
                businessTaskId);
    }

    /** Прямая вставка сохранённого результата (симуляция записей пресетов WP-03-02). */
    protected long insertResult(UUID businessTaskId, String outcome, String deliveryMode, String deliveryStatus,
                                String createdUnderPreset) {
        return insertResult(businessTaskId, outcome, deliveryMode, deliveryStatus, createdUnderPreset,
                null, null, null);
    }

    protected long insertResult(UUID businessTaskId, String outcome, String deliveryMode, String deliveryStatus,
                                String createdUnderPreset, OffsetDateTime scheduledDeliveryAt, UUID operationId,
                                UUID correlationId) {
        insertTask(businessTaskId);
        UUID resultId = UUID.randomUUID();
        Boolean success = "SUCCESS".equals(outcome);
        Long originOperationId = null;
        if (operationId != null) {
            originOperationId = jdbcTemplate.queryForObject(
                    "SELECT id FROM incoming_operation WHERE operation_id = ?", Long.class, operationId);
        }
        return jdbcTemplate.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            correlation_id, delivery_mode, delivery_status, scheduled_delivery_at)
                        VALUES (?, (SELECT id FROM external_task WHERE business_task_id = ?), ?, 'EXECUTION', ?,
                                ?::jsonb, ?, now(), now(), ?, ?, ?, ?, ?)
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                resultId, businessTaskId, originOperationId, outcome,
                success ? "{\"processed\":true}" : null,
                success ? null : "Ошибка исполнения",
                createdUnderPreset, correlationId, deliveryMode, deliveryStatus, scheduledDeliveryAt).get(0);
    }

    /**
     * Прямая вставка результата с отложенной доставкой: время планирования
     * вычисляется часами PostgreSQL (now() + interval), чтобы CHECK
     * scheduled_delivery_at >= created_at не зависел от расхождения часов JVM
     * и контейнера БД.
     */
    protected long insertScheduledDelayResult(UUID businessTaskId, String delayInterval) {
        insertTask(businessTaskId);
        return jdbcTemplate.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            correlation_id, delivery_mode, delivery_status, scheduled_delivery_at)
                        VALUES (?, (SELECT id FROM external_task WHERE business_task_id = ?), NULL, 'EXECUTION',
                                'SUCCESS', '{"processed":true}', NULL, now(), now(), 'DELAYED_RESULT_10S',
                                NULL, 'AUTOMATIC', 'SCHEDULED_DELAY', now() + CAST(? AS interval))
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                UUID.randomUUID(), businessTaskId, delayInterval).get(0);
    }

    protected String resultResultId(long seq) {
        return jdbcTemplate.queryForObject("SELECT result_id::text FROM result WHERE seq = ?", String.class, seq);
    }

    protected void setActivePreset(String preset) {
        jdbcTemplate.update("UPDATE scenario_state SET active_preset = ? WHERE id = 1", preset);
    }

    protected record SubmittedTask(UUID businessTaskId, UUID operationId, UUID correlationId) {
    }

    @FunctionalInterface
    protected interface ThrowingCondition {
        boolean check() throws Exception;
    }
}
