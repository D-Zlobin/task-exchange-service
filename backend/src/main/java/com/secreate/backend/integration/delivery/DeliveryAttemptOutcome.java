package com.secreate.backend.integration.delivery;

/**
 * Итог одной физической отправки: либо подтверждение приёма (202 + корректное
 * тело), либо классифицированная ошибка. Временные ошибки повторяются без
 * лимита, постоянные останавливают автоматические отправки.
 */
public sealed interface DeliveryAttemptOutcome {

    /** Подтверждение приёма; responsePayload — снимок тела ответа. */
    record Accepted(String responsePayload, long durationMs) implements DeliveryAttemptOutcome {
    }

    /**
     * Ошибка обмена. temporary=true — повтор по экспоненциальной паузе;
     * errorClass — значение delivery_operations.error_class; responseStatus —
     * краткий итог ответа; поля ответа null при отсутствии ответа.
     */
    record Failed(boolean temporary, String errorClass, String errorDetail,
                  String responseStatus, String responsePayload, long durationMs)
            implements DeliveryAttemptOutcome {

        static Failed temporary(String errorClass, String errorDetail,
                                String responseStatus, String responsePayload, long durationMs) {
            return new Failed(true, errorClass, errorDetail, responseStatus, responsePayload, durationMs);
        }

        static Failed permanent(String errorClass, String errorDetail,
                                String responseStatus, String responsePayload, long durationMs) {
            return new Failed(false, errorClass, errorDetail, responseStatus, responsePayload, durationMs);
        }
    }
}
