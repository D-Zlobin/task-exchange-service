package com.secreate.backend.integration.results;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Общий обработчик входящих результатов: валидация по схеме, одна транзакция
 * PostgreSQL на сообщение (запись получения, условный указатель актуальности,
 * состояние обмена, событие истории) и безопасные записи входящих ошибок без
 * изменения бизнес-состояния (main-db §3.9–§3.10, §6.4, §7). Единая точка
 * обработки обоих каналов (решение координатора 3C): callback вызывает
 * receive(rawBody) — source = CALLBACK без запуска; сверка вызывает
 * receive(rawBody, reconciliationRunId) — source = RECONCILIATION со ссылкой
 * на запуск. Каждое фактическое сообщение сохраняется отдельной записью;
 * occurred_at не влияет на актуальность (актуально последнее полученное).
 */
public class ResultProcessingService {

    /**
     * Классификация обработанного сообщения для статистики и расхождений
     * сверки (main-db §3.12, §6.5); callback-контур её не использует.
     */
    public enum Classification {
        /** Новый результат, отсутствовавший во входящих: зафиксировано расхождение и восстановление. */
        RESTORED,
        /** Новая запись получения уже известного результата (пересечение каналов, иное содержимое). */
        INSERTED,
        /** Повтор уже принятого сообщения (business_task_id, result_id, occurred_at, outcome). */
        DUPLICATE,
        /** Сообщение ссылается на неизвестное задание; записано во входящие ошибки. */
        UNKNOWN_TASK,
        /** Сообщение не прошло валидацию схемы; записано во входящие ошибки. */
        MALFORMED
    }

    /** Итог приёма для HTTP-слоя: 202 с фактическим receivedAt либо безопасный отказ. */
    public record Acceptance(boolean accepted, OffsetDateTime receivedAt,
                             int errorStatus, String errorCode, String errorMessage,
                             Classification classification) {

        static Acceptance accepted(OffsetDateTime receivedAt, Classification classification) {
            return new Acceptance(true, receivedAt, 0, null, null, classification);
        }

        static Acceptance rejected(int status, String code, String message, Classification classification) {
            return new Acceptance(false, null, status, code, message, classification);
        }
    }

    private static final int VALIDATION_ERROR_STATUS = 400;
    private static final int CONFLICT_STATUS = 409;
    private static final int TEMPORARY_FAILURE_STATUS = 500;

    private final TransactionTemplate transaction;
    private final ResultMessageValidator validator;
    private final ReceivedResultRepository repository;
    private final InboundErrorRecorder errorRecorder;
    private final Clock clock;

    public ResultProcessingService(PlatformTransactionManager transactionManager,
                                   ReceivedResultRepository repository,
                                   InboundErrorRecorder errorRecorder,
                                   Clock clock) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.validator = new ResultMessageValidator();
        this.repository = repository;
        this.errorRecorder = errorRecorder;
        this.clock = clock;
    }

    /** Callback эмулятора: source = CALLBACK, без запуска сверки. */
    public Acceptance receive(String rawBody) {
        return receive(rawBody, null);
    }

    /**
     * Обработка сообщения любого канала. reconciliationRunId = null — callback;
     * иначе запуск сверки: сообщение обрабатывается в транзакции запуска
     * (REQUIRED присоединяется к ней), поэтому неожиданный сбой не маскируется
     * записью входящей ошибки, а пробрасывается — запуск целиком завершается
     * FAILED и повторяет диапазон следующим прогоном, не засоряя реестр
     * входящих ошибок повторами одного сбоя (main-db §6.5).
     */
    public Acceptance receive(String rawBody, UUID reconciliationRunId) {
        OffsetDateTime receivedAt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        ResultMessageValidator.ValidationOutcome validation = validator.validate(rawBody);
        if (!validation.valid()) {
            errorRecorder.recordMalformed(receivedAt, rawBody,
                    validator.extractIdentifiers(rawBody), validation.violations());
            return Acceptance.rejected(VALIDATION_ERROR_STATUS, "VALIDATION_ERROR",
                    "Сообщение результата повреждено или не соответствует схеме", Classification.MALFORMED);
        }
        ResultMessage message = validation.message();
        Processing processing;
        try {
            processing = transaction.execute(status -> process(message, receivedAt, reconciliationRunId));
        } catch (RuntimeException failure) {
            if (reconciliationRunId != null) {
                throw failure;
            }
            // Любой неожиданный сбой откатывает транзакцию обработки целиком;
            // состояние не меняется, сообщение остаётся открытой ошибкой.
            errorRecorder.recordTemporarilyUnprocessable(receivedAt, message, rawBody, failure);
            return Acceptance.rejected(TEMPORARY_FAILURE_STATUS, "INTERNAL_ERROR",
                    "Сообщение временно необработано", null);
        }
        if (processing.unknownTask()) {
            errorRecorder.recordUnknownBusinessTask(receivedAt, message, rawBody);
            if (reconciliationRunId != null) {
                repository.insertMissingInboundFinding(reconciliationRunId, message,
                        "Результат " + message.resultId() + " внешнего журнала ссылается на неизвестное задание "
                                + message.businessTaskId() + "; сообщение записано в реестр входящих ошибок");
            }
            return Acceptance.rejected(CONFLICT_STATUS, "CONFLICT",
                    "Сообщение ссылается на неизвестное задание", Classification.UNKNOWN_TASK);
        }
        return Acceptance.accepted(receivedAt, processing.classification());
    }

    private Processing process(ResultMessage message, OffsetDateTime receivedAt, UUID reconciliationRunId) {
        if (!repository.lockTask(message.businessTaskId())) {
            return Processing.unknown();
        }
        boolean reconciliation = reconciliationRunId != null;
        // Проверки до вставки: пропуск результата и статистика дублей сверки
        // (main-db §6.5); под блокировкой задания гонки каналов сериализованы.
        boolean priorSameResult = reconciliation
                && repository.existsReceipt(message.businessTaskId(), message.resultId());
        boolean priorIdentical = reconciliation && repository.existsIdenticalReceipt(
                message.businessTaskId(), message.resultId(), message.occurredAt(), message.outcome());
        ReceivedResultRepository.InsertedResult inserted = reconciliation
                ? repository.insertReceivedResult(message, receivedAt, reconciliationRunId)
                : repository.insertReceivedResult(message, receivedAt);
        boolean actual = repository.makeActualIfNewer(
                message.businessTaskId(), inserted.id(), inserted.receiveSequence());
        if (actual) {
            repository.completeExchangeProcessing(message.businessTaskId(), receivedAt);
        }
        if (!reconciliation) {
            repository.insertResultReceivedHistory(message.businessTaskId(), receivedAt,
                    inserted.id(), message, inserted.receiveSequence(), actual);
            return Processing.stored(Classification.INSERTED);
        }
        if (priorIdentical) {
            repository.insertReconciledResultHistory(message.businessTaskId(), receivedAt, inserted.id(),
                    message, inserted.receiveSequence(), actual, reconciliationRunId, false);
            return Processing.stored(Classification.DUPLICATE);
        }
        if (priorSameResult) {
            repository.insertReconciledResultHistory(message.businessTaskId(), receivedAt, inserted.id(),
                    message, inserted.receiveSequence(), actual, reconciliationRunId, false);
            return Processing.stored(Classification.INSERTED);
        }
        repository.insertReconciledResultHistory(message.businessTaskId(), receivedAt, inserted.id(),
                message, inserted.receiveSequence(), actual, reconciliationRunId, true);
        repository.insertMissingInboundFinding(reconciliationRunId, message,
                "Результат " + message.resultId() + " задания " + message.businessTaskId()
                        + " отсутствовал во входящих (callback не был получен) и восстановлен этим запуском сверки");
        return Processing.stored(Classification.RESTORED);
    }

    private record Processing(boolean unknownTask, Classification classification) {

        static Processing unknown() {
            return new Processing(true, Classification.UNKNOWN_TASK);
        }

        static Processing stored(Classification classification) {
            return new Processing(false, classification);
        }
    }
}
