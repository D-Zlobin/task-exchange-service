package com.secreate.backend.integration.delivery;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * Обработка готовых записей очереди: одна транзакция на запись захватывает
 * строки PostgreSQL (FOR UPDATE SKIP LOCKED), создаёт журнальную запись
 * попытки с новым operation_id и correlation ID, выполняет реальный HTTP-вызов
 * и фиксирует итог. Блокировка удерживается на всю физическую отправку: между
 * перепроверкой состояния и отправкой не вклинивается ручное закрытие, а
 * перезапуск после коммита сохраняет очередь и attempt_count (main-db §6.3).
 */
public class DeliveryProcessor {

    private final TransactionTemplate transaction;
    private final DeliveryQueueRepository repository;
    private final EmulatorDeliveryClient client;
    private final DeliveryBackoffPolicy backoffPolicy;
    private final Clock clock;
    private final int batchSize;

    public DeliveryProcessor(PlatformTransactionManager transactionManager,
                             DeliveryQueueRepository repository,
                             EmulatorDeliveryClient client,
                             DeliveryBackoffPolicy backoffPolicy,
                             Clock clock,
                             int batchSize) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.client = client;
        this.backoffPolicy = backoffPolicy;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /**
     * Отправляет готовые записи, максимум batchSize за вызов. Неожиданный сбой
     * одной записи откатывает её транзакцию и обрывает тик, чтобы не зациклить
     * повторный захват той же записи; классифицированные ошибки доставки — это
     * штатный итог, а не исключение.
     */
    public int processDue() {
        int processed = 0;
        while (processed < batchSize) {
            boolean claimed = transaction.execute(status -> processOne());
            if (!claimed) {
                break;
            }
            processed++;
        }
        return processed;
    }

    /** Выполняет конкретный ручной retry в транзакции действия оператора. */
    public void processManualRetry(UUID businessTaskId) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        boolean claimed = transaction.execute(status -> processClaimed(
                repository.claimManualRetry(businessTaskId, now), now));
        if (!claimed) {
            throw new IllegalStateException("Сохранённый ручной retry не найден: " + businessTaskId);
        }
    }

    /** Одна запись в одной транзакции; false — готовых записей не осталось. */
    private boolean processOne() {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        return processClaimed(repository.claimNextDue(now), now);
    }

    private boolean processClaimed(Optional<DeliveryQueueRepository.ClaimedEntry> claimed, OffsetDateTime now) {
        if (claimed.isEmpty()) {
            return false;
        }
        DeliveryQueueRepository.ClaimedEntry entry = claimed.get();

        UUID operationId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        int attemptNo = entry.attemptCount() + 1;
        String requestPayload = buildRequestPayload(entry, operationId, correlationId);
        repository.insertOperation(operationId, entry.businessTaskId(), attemptNo, now,
                requestPayload, correlationId, entry.operationTrigger(), entry.pendingOperatorId());
        if (entry.pendingTrigger() != null) {
            repository.consumePendingTrigger(entry.businessTaskId());
        }
        repository.insertHistoryEvent(entry.businessTaskId(), "OPERATION_SENT", now, operationId, null);

        EmulatorDeliveryClient.DeliveryAttempt attempt = new EmulatorDeliveryClient.DeliveryAttempt(
                entry.businessTaskId(), operationId, correlationId, entry.title(), entry.description());
        DeliveryAttemptOutcome outcome = client.send(attempt);
        applyOutcome(entry.businessTaskId(), now, attemptNo, operationId, outcome);
        return true;
    }

    private void applyOutcome(UUID businessTaskId, OffsetDateTime now, int attemptNo,
                              UUID operationId, DeliveryAttemptOutcome outcome) {
        if (outcome instanceof DeliveryAttemptOutcome.Accepted accepted) {
            repository.applyAccepted(businessTaskId, now, attemptNo, operationId,
                    accepted.responsePayload(), accepted.durationMs());
            return;
        }
        DeliveryAttemptOutcome.Failed failed = (DeliveryAttemptOutcome.Failed) outcome;
        if (failed.temporary()) {
            Duration delay = backoffPolicy.nextDelay(attemptNo);
            OffsetDateTime nextAttemptAt = now.plus(delay);
            repository.applyTemporaryFailure(businessTaskId, now, attemptNo, nextAttemptAt,
                    operationId, failed.responseStatus(), failed.responsePayload(),
                    failed.errorClass(), failed.errorDetail(), failed.durationMs());
        } else {
            repository.applyPermanentFailure(businessTaskId, now, attemptNo,
                    operationId, failed.responseStatus(), failed.responsePayload(),
                    failed.errorClass(), failed.errorDetail(), failed.durationMs());
        }
    }

    /** Канонический снимок отправленного запроса для журнала операций. */
    private String buildRequestPayload(DeliveryQueueRepository.ClaimedEntry entry,
                                       UUID operationId, UUID correlationId) {
        return "{\"businessTaskId\":\"" + entry.businessTaskId() + "\","
                + "\"operationId\":\"" + operationId + "\","
                + "\"title\":" + jsonString(entry.title()) + ","
                + "\"description\":" + jsonString(entry.description()) + ","
                + "\"correlationId\":\"" + correlationId + "\"}";
    }

    private String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
