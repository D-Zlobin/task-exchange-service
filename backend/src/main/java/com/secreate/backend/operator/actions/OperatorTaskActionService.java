package com.secreate.backend.operator.actions;

import com.secreate.backend.integration.delivery.DeliveryProcessor;
import com.secreate.backend.security.api.ApiFieldError;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Ручные retry и manual-close оператора (WP-03-10, main-db §6.2–§6.3,
 * domain §2.2, §4.2). Одна транзакция на действие: блокировки строк tasks и
 * delivery_queue сериализуют гонки с планировщиком, callback, сверкой и
 * параллельными действиями; проверки правил выполняются только под
 * блокировкой. Ключ идемпотентности расходуется лишь успешным изменением:
 * повтор того же действия с тем же ключом возвращает текущее состояние без
 * второго изменения, повтор с другим телом — 409 IDEMPOTENCY_CONFLICT.
 * Retry сохраняет ручной триггер и немедленно отправляет задание в той же транзакции:
 * физическая операция MANUAL_RETRY с новым operation_id и correlation ID
 * создаётся до коммита; разные ключи не коалесцируются, а повтор одного ключа не отправляет повторно.
 */
public class OperatorTaskActionService {

    /** Итог действия: replayed = true — повтор без новых изменений и событий. */
    public record ActionResult(UUID businessTaskId, boolean replayed) {
    }

    private static final String ACTION_RETRY = "RETRY";
    private static final String ACTION_MANUAL_CLOSE = "MANUAL_CLOSE";

    private final TransactionTemplate transaction;
    private final OperatorTaskActionRepository repository;
    private final DeliveryProcessor deliveryProcessor;
    private final Clock clock;

    public OperatorTaskActionService(PlatformTransactionManager transactionManager,
                                     OperatorTaskActionRepository repository,
                                     DeliveryProcessor deliveryProcessor,
                                     Clock clock) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.deliveryProcessor = deliveryProcessor;
        this.clock = clock;
    }

    /**
     * POST /api/operator/tasks/{id}/retry: разрешён, пока задание не закрыто
     * вручную и актуальный фактический результат не успешен. Переводит обмен
     * в PENDING_SEND с немедленной попыткой и сохранённым триггером
     * MANUAL_RETRY; каждый намеренный retry (новый ключ) — отдельное действие.
     */
    public ActionResult retry(String operatorLogin, UUID businessTaskId, String idempotencyKey) {
        String requestHash = ActionRequestHasher.retryRequestHash();
        return transaction.execute(status -> retryInTransaction(
                operatorLogin, businessTaskId, idempotencyKey, requestHash));
    }

    private ActionResult retryInTransaction(String operatorLogin, UUID businessTaskId,
                                            String idempotencyKey, String requestHash) {
        UUID operatorId = requireOperator(operatorLogin);
        lockTaskOrThrowNotFound(businessTaskId);

        var existingKey = repository.findActionKey(operatorId, ACTION_RETRY, businessTaskId, idempotencyKey);
        if (existingKey.isPresent()) {
            if (!existingKey.get().requestHash().equals(requestHash)) {
                throw new OperatorTaskActionException(409, "IDEMPOTENCY_CONFLICT",
                        "Ключ идемпотентности уже использован с другим содержимым запроса");
            }
            return new ActionResult(businessTaskId, true);
        }

        var closure = repository.findManualClosure(businessTaskId);
        if (closure.isPresent()) {
            throw new OperatorTaskActionException(409, "INVALID_STATE_TRANSITION",
                    "Задание закрыто оператором и не может быть отправлено повторно");
        }
        requireNoActualSuccess(businessTaskId);

        OffsetDateTime now = now();
        repository.scheduleManualRetry(businessTaskId, operatorId, now);
        repository.insertActionKey(operatorId, ACTION_RETRY, businessTaskId, idempotencyKey, requestHash,
                "{\"exchangeState\":\"PENDING_SEND\"}", now);
        repository.insertHistoryEvent(businessTaskId, "RETRY_REQUESTED", now, operatorId, null, null);
        deliveryProcessor.processManualRetry(businessTaskId);
        return new ActionResult(businessTaskId, false);
    }

    /**
     * POST /api/operator/tasks/{id}/manual-close: разрешён с обязательной
     * причиной, пока актуальный фактический результат не успешен. Первое
     * закрытие фиксирует причину, автора и время навсегда; повтор с той же
     * канонической причиной (даже с новым ключом) возвращает текущее
     * состояние без нового события, другая причина — 409 CONFLICT. Закрытие
     * не создаёт факт внешнего успеха и не блокирует приём поздних результатов.
     * Причина обрезается по краям и повторно валидируется (1..1000), чтобы
     * правило не зависело от вызывающего слоя; отказ ключа не расходует.
     */
    public ActionResult manualClose(String operatorLogin, UUID businessTaskId, String idempotencyKey,
                                    String reason) {
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty() || trimmedReason.length() > 1000) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR", "Ошибка валидации запроса",
                    List.of(new ApiFieldError("reason",
                            "Длина после обрезки пробелов должна быть от 1 до 1000 символов", null)));
        }
        String reasonNorm = ActionRequestHasher.normalizeReason(trimmedReason);
        String requestHash = ActionRequestHasher.closeRequestHash(reasonNorm);
        return transaction.execute(status -> manualCloseInTransaction(
                operatorLogin, businessTaskId, idempotencyKey, trimmedReason, reasonNorm, requestHash));
    }

    private ActionResult manualCloseInTransaction(String operatorLogin, UUID businessTaskId,
                                                  String idempotencyKey, String reason,
                                                  String reasonNorm, String requestHash) {
        UUID operatorId = requireOperator(operatorLogin);
        lockTaskOrThrowNotFound(businessTaskId);

        var existingKey = repository.findActionKey(operatorId, ACTION_MANUAL_CLOSE, businessTaskId, idempotencyKey);
        if (existingKey.isPresent()) {
            if (!existingKey.get().requestHash().equals(requestHash)) {
                throw new OperatorTaskActionException(409, "IDEMPOTENCY_CONFLICT",
                        "Ключ идемпотентности уже использован с другим содержимым запроса");
            }
            return new ActionResult(businessTaskId, true);
        }

        var closure = repository.findManualClosure(businessTaskId);
        if (closure.isPresent()) {
            if (closure.get().reasonNorm().equals(reasonNorm)) {
                return new ActionResult(businessTaskId, true);
            }
            throw new OperatorTaskActionException(409, "CONFLICT",
                    "Задание уже закрыто с другой причиной; первое закрытие не переписывается");
        }
        requireNoActualSuccess(businessTaskId);

        OffsetDateTime now = now();
        repository.insertManualClosure(businessTaskId, reason, reasonNorm, operatorId, now);
        repository.applyManualClosure(businessTaskId, now);
        repository.insertActionKey(operatorId, ACTION_MANUAL_CLOSE, businessTaskId, idempotencyKey, requestHash,
                "{\"exchangeState\":\"MANUALLY_CLOSED\"}", now);
        repository.insertHistoryEvent(businessTaskId, "MANUALLY_CLOSED", now, operatorId, reason, null);
        return new ActionResult(businessTaskId, false);
    }

    private UUID requireOperator(String operatorLogin) {
        return repository.findUserIdByLogin(operatorLogin)
                .orElseThrow(() -> new OperatorTaskActionException(401, "UNAUTHORIZED",
                        "Пользователь оператор не найден"));
    }

    /**
     * Блокировки под действие: строка задания, затем строка очереди. Отсутствие
     * задания — 404; отсутствие очереди при существующем задании нарушает
     * инвариант атомарного создания и считается внутренним сбоем.
     */
    private void lockTaskOrThrowNotFound(UUID businessTaskId) {
        if (!repository.lockTaskRow(businessTaskId)) {
            throw new OperatorTaskActionException(404, "NOT_FOUND", "Задание не найдено");
        }
        if (!repository.lockQueueRow(businessTaskId)) {
            throw new IllegalStateException("Запись очереди задания отсутствует: " + businessTaskId);
        }
    }

    private void requireNoActualSuccess(UUID businessTaskId) {
        var outcome = repository.findActualOutcome(businessTaskId);
        if (outcome.isPresent() && "SUCCESS".equals(outcome.get())) {
            throw new OperatorTaskActionException(409, "INVALID_STATE_TRANSITION",
                    "Задание имеет актуальный успешный фактический результат");
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
