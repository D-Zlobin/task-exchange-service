package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.management.ManagementApiTestBase;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Общая поддержка профильных проверок WP-02-09: сессия владельца, чтение JSON
 * и воспроизводимая подготовка данных прямыми INSERT в реальной PostgreSQL
 * эмулятора (та же схема V1–V3, что использует приём WP-02-04).
 */
abstract class ManagementReadTestSupport extends ManagementApiTestBase {

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    protected String ownerCookie() {
        return SESSION_COOKIE_NAME + "=" + sessionCookieValue(login(OWNER_LOGIN, OWNER_PASSWORD));
    }

    protected JsonNode getOk(String path) {
        ResponseEntity<String> response = get(path, ownerCookie());
        assertThat(response.getStatusCode()).as("GET %s", path).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotBlank();
        try {
            return objectMapper.readTree(response.getBody());
        } catch (Exception exception) {
            throw new IllegalStateException("Ответ не является JSON: " + response.getBody(), exception);
        }
    }

    protected long tableCount(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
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

    protected long insertResult(UUID resultId, long taskId, long originOperationId, String outcome,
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
}
