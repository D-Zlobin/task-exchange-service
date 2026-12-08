package com.secreate.backend.task.query.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.task.query.api.HistoryEntry;
import com.secreate.backend.task.query.api.HistoryEventType;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.HistoryRow;

import java.util.Optional;
import java.util.UUID;

/**
 * Проекция внутренних событий task_history на пользовательские типы контракта
 * (HistoryEventType). Сообщения — понятные описания без stack trace, секретов
 * и внутренних деталей обмена; исход ошибки исполнения переносится из
 * сохранённого пользовательского сообщения результата.
 */
public class HistoryProjector {

    private static final String USER = "USER";
    private final JsonMapper json = JsonMapper.builder().build();

    public Optional<HistoryEntry> project(HistoryRow row) {
        String author = USER.equals(row.actorKind()) && row.actorLogin() != null
                ? row.actorLogin()
                : "SYSTEM";
        return switch (row.eventType()) {
            case "TASK_CREATED" -> {
                UUID correctedFrom = extractCorrectedFrom(row.detailJson());
                if (correctedFrom != null) {
                    yield Optional.of(entry(row, HistoryEventType.CORRECTED_COPY_CREATED, author,
                            "Создана исправленная копия задания", correctedFrom));
                }
                yield Optional.of(entry(row, HistoryEventType.TASK_CREATED, author,
                        "Задание создано", null));
            }
            case "ACCEPTED" -> Optional.of(entry(row, HistoryEventType.ACCEPTANCE_CONFIRMED, author,
                    "Приём задания подтверждён внешним сервисом", null));
            case "PERMANENT_FAILURE" -> Optional.of(entry(row, HistoryEventType.CONTENT_ERROR, author,
                    "Внешний сервис отклонил содержимое задания", null));
            case "MANUALLY_CLOSED" -> Optional.of(entry(row, HistoryEventType.MANUAL_CLOSE, author,
                    "Задание закрыто оператором вручную", null));
            case "RETRY_REQUESTED" -> Optional.of(entry(row, HistoryEventType.MANUAL_RETRY, author,
                    "Оператор запланировал повторную отправку задания", null));
            case "RESULT_RECEIVED", "RESULT_RECOVERED" -> {
                if ("FAILURE".equals(row.resultOutcome())) {
                    yield Optional.of(entry(row, HistoryEventType.EXECUTION_ERROR, author,
                            row.resultError() != null ? row.resultError() : "Внешнее исполнение завершилось ошибкой",
                            null));
                }
                String message = "RESULT_RECOVERED".equals(row.eventType())
                        ? "Результат исполнения получен и восстановлен сверкой"
                        : "Получен результат исполнения";
                yield Optional.of(entry(row, HistoryEventType.RESULT_RECEIVED, author, message, null));
            }
            default -> Optional.empty();
        };
    }

    private HistoryEntry entry(HistoryRow row, HistoryEventType type, String author,
                               String message, UUID businessTaskId) {
        return new HistoryEntry(
                row.occurredAt(),
                type,
                author,
                message,
                row.reason(),
                businessTaskId,
                row.operationId(),
                row.resultUuid());
    }

    private UUID extractCorrectedFrom(String detailJson) {
        if (detailJson == null) {
            return null;
        }
        try {
            JsonNode node = json.readTree(detailJson).get("correctedFromTaskId");
            return node != null && node.isTextual() ? UUID.fromString(node.asText()) : null;
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return null;
        }
    }
}
