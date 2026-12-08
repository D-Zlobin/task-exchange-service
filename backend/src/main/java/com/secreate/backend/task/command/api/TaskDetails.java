package com.secreate.backend.task.command.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Карточка задания (OpenAPI TaskDetails): раздельные блоки приёма, требуемого
 * действия и фактического результата; внутренний статус очереди не возвращается.
 */
public record TaskDetails(
        UUID businessTaskId,
        String title,
        String description,
        OffsetDateTime createdAt,
        String initiatorLogin,
        UUID correctedFromTaskId,
        UserStatus userStatus,
        Acceptance acceptance,
        RequiredAction requiredAction,
        ActualResult actualResult,
        ManualClose manualClose) {

    public enum UserStatus {
        SENDING,
        DONE,
        ACTION_REQUIRED,
        CLOSED_BY_OPERATOR
    }

    public record Acceptance(boolean confirmed, OffsetDateTime confirmedAt) {
    }

    public record RequiredAction(RequiredActionType type, String message) {

        public enum RequiredActionType {
            NONE,
            CORRECTED_COPY_REQUIRED
        }
    }

    public record ActualResult(ActualOutcome outcome, JsonNode payload, String userMessage) {

        public enum ActualOutcome {
            NOT_CONFIRMED,
            SUCCESS,
            FAILURE
        }
    }

    public record ManualClose(String closedBy, OffsetDateTime closedAt, String reason) {
    }
}
