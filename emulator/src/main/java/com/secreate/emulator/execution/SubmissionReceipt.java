package com.secreate.emulator.execution;

import java.util.UUID;

/**
 * Подтверждение приёма входящей операции: синхронный ответ не является
 * записью о фактическом исполнении.
 */
public record SubmissionReceipt(UUID businessTaskId, UUID operationId) {

    public static final String STATUS_ACCEPTED = "ACCEPTED";

    public static SubmissionReceipt accepted(UUID businessTaskId, UUID operationId) {
        return new SubmissionReceipt(businessTaskId, operationId);
    }
}
