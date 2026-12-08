package com.secreate.backend.integration.results;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Безопасная запись входящих ошибок callback в общий реестр inbound_errors
 * (main-db §3.10): класс, диагностика без stack trace и секретов, очищенный
 * payload. Заголовки аутентификации и сервисный токен никогда не сохраняются.
 * Вставки выполняются вне транзакции обработки: запись об ошибке переживает
 * откат повреждённого сообщения, а сам реестр не трогает бизнес-состояние.
 */
public class InboundErrorRecorder {

    private static final int MAX_DIAGNOSTIC_LENGTH = 4000;
    private static final int MAX_SANITIZED_JSON_CHARS = 65536;
    private static final int MAX_RAW_PREVIEW_CHARS = 2000;

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public InboundErrorRecorder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Повреждённое сообщение (не JSON или нарушение схемы), включая случай без business_task_id. */
    public void recordMalformed(OffsetDateTime receivedAt, String rawBody,
                                ResultMessageValidator.ExtractedIds ids, List<String> violations) {
        insert(receivedAt, ids, "MALFORMED_PAYLOAD",
                violations.stream().distinct().collect(Collectors.joining("; ")),
                sanitizedPayload(rawBody), true);
    }

    /** Корректное сообщение с неизвестным основному приложению business_task_id. */
    public void recordUnknownBusinessTask(OffsetDateTime receivedAt, ResultMessage message, String rawBody) {
        insert(receivedAt,
                new ResultMessageValidator.ExtractedIds(
                        message.businessTaskId(), message.operationId(), message.resultId()),
                "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание " + message.businessTaskId(),
                sanitizedPayload(rawBody), true);
    }

    /** Неожиданный сбой обработки корректного сообщения: состояние не изменилось, повтор возможен. */
    public void recordTemporarilyUnprocessable(OffsetDateTime receivedAt, ResultMessage message,
                                               String rawBody, RuntimeException failure) {
        insert(receivedAt,
                new ResultMessageValidator.ExtractedIds(
                        message.businessTaskId(), message.operationId(), message.resultId()),
                "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки: " + failure.getClass().getSimpleName() + " " + safeMessage(failure),
                sanitizedPayload(rawBody), true);
    }

    /** Сообщение без успешной сервисной аутентификации: только просмотр и закрытие (domain §3, П09). */
    public void recordUnauthenticated(OffsetDateTime receivedAt) {
        insert(receivedAt, new ResultMessageValidator.ExtractedIds(null, null, null),
                "UNAUTHENTICATED",
                "Сообщение отклонено: неверный или отсутствующий сервисный токен; тело не сохранено",
                "{}", false);
    }

    private void insert(OffsetDateTime receivedAt, ResultMessageValidator.ExtractedIds ids,
                        String errorClass, String diagnostic, String sanitizedPayload, boolean authPassed) {
        jdbc.update("INSERT INTO inbound_errors (received_at, business_task_id, operation_id, result_id,"
                        + " error_class, diagnostic, sanitized_payload, auth_passed, status)"
                        + " VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, 'OPEN')",
                Timestamp.from(receivedAt.toInstant()),
                ids.businessTaskId(), ids.operationId(), ids.resultId(),
                errorClass, truncate(diagnostic, MAX_DIAGNOSTIC_LENGTH), sanitizedPayload, authPassed);
    }

    /**
     * Санитизация: тело сохраняется как JSON, когда оно разбирается; иначе —
     * маркер с усечённым предпросмотром. Размер ограничен, переписывание
     * структуры не выполняется: заголовки запроса в тело не входят и сюда
     * не попадают, поэтому секреты аутентификации не сохраняются.
     */
    String sanitizedPayload(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "{}";
        }
        try {
            JsonNode node = json.readTree(rawBody);
            String serialized = node.toString();
            if (serialized.length() <= MAX_SANITIZED_JSON_CHARS) {
                return serialized;
            }
            ObjectNode truncated = json.createObjectNode();
            truncated.put("truncated", true);
            truncated.put("rawPreview", serialized.substring(0, MAX_SANITIZED_JSON_CHARS));
            return truncated.toString();
        } catch (Exception e) {
            ObjectNode unparseable = json.createObjectNode();
            unparseable.put("unparseable", true);
            unparseable.put("rawPreview",
                    rawBody.substring(0, Math.min(rawBody.length(), MAX_RAW_PREVIEW_CHARS)));
            return unparseable.toString();
        }
    }

    private String safeMessage(RuntimeException failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return "";
        }
        return truncate(message.replaceAll("[\\r\\n]+", " "), MAX_DIAGNOSTIC_LENGTH / 2);
    }

    private String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
