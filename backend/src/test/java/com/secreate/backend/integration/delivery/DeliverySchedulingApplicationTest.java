package com.secreate.backend.integration.delivery;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сквозная проверка проводки доставки в полном контексте приложения: реальный
 * планировщик (@EnableScheduling) на случайном порте (server.port=0), реальная
 * PostgreSQL 16 (Testcontainers) и реальный HTTP к подменному эмулятору.
 * Сценарий: временный 503 → автоматический повтор с короткой паузой →
 * подтверждение приёма; второе задание получает постоянный 422.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "secreate.delivery.scheduler-delay=100",
                "secreate.delivery.scheduler-initial-delay=100",
                "secreate.delivery.retry-base-delay=PT0.2S",
                "secreate.delivery.retry-max-delay=PT0.5S",
                "secreate.delivery.retry-jitter=0",
                "secreate.delivery.connect-timeout=PT0.5S",
                "secreate.delivery.read-timeout=PT1S"
        })
class DeliverySchedulingApplicationTest {

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();
    private static final String ERROR_503 = "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\","
            + "\"message\":\"Временный отказ\",\"path\":\"/external-api/tasks\"}";
    private static final String ERROR_422 = "{\"status\":422,\"code\":\"CONTENT_REJECTED\","
            + "\"message\":\"Содержимое отклонено\",\"path\":\"/external-api/tasks\"}";
    private static final FakeEmulatorServer EMULATOR = FakeEmulatorServer.start(
            FakeEmulatorServer.ResponseScript.Fixed.fixed(503, ERROR_503),
            FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE,
            FakeEmulatorServer.ResponseScript.Fixed.fixed(422, ERROR_422));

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
        registry.add("secreate.delivery.emulator-base-url", EMULATOR::baseUrl);
    }

    @AfterAll
    static void stopEmulator() {
        EMULATOR.close();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void schedulerDeliversAcceptedTaskAndStopsOnPermanentRejection() {
        UUID initiatorId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', 'Инициатор', true, ?)",
                initiatorId, "app-" + UUID.randomUUID(), Timestamp.from(now.toInstant()));

        UUID retriedTask = insertTask(initiatorId, "Задание с повтором", "Описание", now, null);
        // Второе задание пока не готово: next_attempt_at в будущем, чтобы скрипт
        // подменного эмулятора консьюмился в детерминированном порядке.
        UUID rejectedTask = insertTask(initiatorId, "Задание с отказом", "Описание", now,
                now.plusMinutes(10));

        awaitUntil(() -> "PENDING_RESULT".equals(queueState(retriedTask)), Duration.ofSeconds(15));

        List<DeliveryTestDatabase.OperationRow> retriedOperations = operations(retriedTask);
        assertThat(retriedOperations).hasSize(2);
        assertThat(retriedOperations.get(0).errorClass()).isEqualTo("TEMPORARY_REJECT");
        assertThat(retriedOperations.get(1).responseStatus()).isEqualTo("ACCEPTED");
        assertThat(retriedOperations.get(0).operationId())
                .isNotEqualTo(retriedOperations.get(1).operationId());
        assertThat(acceptedAt(retriedTask)).isNotNull();
        assertThat(historyEventTypes(retriedTask)).contains(
                "OPERATION_SENT", "TEMPORARY_FAILURE", "ACCEPTED");

        jdbc.update("UPDATE delivery_queue SET next_attempt_at = NULL WHERE business_task_id = ?", rejectedTask);
        awaitUntil(() -> "ACTION_REQUIRED".equals(queueState(rejectedTask)), Duration.ofSeconds(15));

        assertThat(operations(rejectedTask)).hasSize(1);
        assertThat(operations(rejectedTask).get(0).errorClass()).isEqualTo("PERMANENT_CONTENT_REJECT");
        assertThat(EMULATOR.requestCount()).isEqualTo(3);
    }

    private UUID insertTask(UUID initiatorId, String title, String description,
                            OffsetDateTime createdAt, OffsetDateTime nextAttemptAt) {
        UUID businessTaskId = UUID.randomUUID();
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                businessTaskId, initiatorId, title, description, Timestamp.from(createdAt.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, 'PENDING_SEND', ?, 0, ?)",
                businessTaskId, nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt.toInstant()),
                Timestamp.from(createdAt.toInstant()));
        return businessTaskId;
    }

    private String queueState(UUID businessTaskId) {
        return jdbc.queryForObject("SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId);
    }

    private OffsetDateTime acceptedAt(UUID businessTaskId) {
        return jdbc.query("SELECT accepted_at FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? rs.getObject("accepted_at", OffsetDateTime.class) : null, businessTaskId);
    }

    private List<DeliveryTestDatabase.OperationRow> operations(UUID businessTaskId) {
        return jdbc.query(
                "SELECT operation_id, correlation_id, attempt_no, response_status, response_payload::text, "
                        + "error_class, error_detail, duration_ms, request_payload::text "
                        + "FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                (rs, rowNum) -> {
                    long duration = rs.getLong("duration_ms");
                    boolean durationIsNull = rs.wasNull();
                    return new DeliveryTestDatabase.OperationRow(
                            rs.getObject("operation_id", UUID.class),
                            rs.getObject("correlation_id", UUID.class),
                            rs.getInt("attempt_no"),
                            rs.getString("response_status"),
                            rs.getString("response_payload"),
                            rs.getString("error_class"),
                            rs.getString("error_detail"),
                            durationIsNull ? null : duration,
                            rs.getString("request_payload"));
                },
                businessTaskId);
    }

    private List<String> historyEventTypes(UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    private void awaitUntil(BooleanSupplier condition, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Условие не выполнено за " + timeout);
    }
}
