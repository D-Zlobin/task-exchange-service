package com.secreate.backend.task.command.api;

import java.util.UUID;

/**
 * Тело запроса создания задания (OpenAPI TaskCreateRequest).
 * Опциональные draftId и correctedFromTaskId — либо null, либо валидный UUID.
 */
public record TaskCreateRequest(String title, String description, UUID draftId, UUID correctedFromTaskId) {
}
