package com.secreate.emulator.api;

import java.util.UUID;

/**
 * Подтверждение приёма операции (SubmitExternalTaskResponse). Это не запись о
 * фактическом исполнении и не пользовательский статус успеха.
 */
public record SubmitExternalTaskResponse(
        UUID businessTaskId,
        UUID operationId,
        String status
) {
}
