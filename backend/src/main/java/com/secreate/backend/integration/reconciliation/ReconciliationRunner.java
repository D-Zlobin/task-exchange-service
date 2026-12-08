package com.secreate.backend.integration.reconciliation;

import com.secreate.backend.integration.results.ResultProcessingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Прогон сверки с внешним журналом результатов (main-db §6.5, П13): одна
 * транзакция PostgreSQL на запуск — блокировка синглтона курсора (сериализация
 * ручных и автоматических запусков), чтение страниц GET /external-api/results
 * по hasMore, обработка каждого сообщения общим ResultProcessingService с
 * runId (source = RECONCILIATION), продвижение курсора и завершение записи
 * запуска. Курсор переживает перезапуск и никогда не откатывается назад;
 * повторный прогон поверх того же диапазона безопасен: получения-дубли
 * сохраняются и учитываются статистикой.
 *
 * Временный сбой (недоступность эмулятора, обрыв, неожиданная ошибка)
 * откатывает прогон целиком: курсор и частичные вставки не применяются,
 * отдельной транзакцией фиксируется запуск FAILED с безопасной причиной,
 * следующий прогон повторяет диапазон без действий владельца.
 */
public class ReconciliationRunner {

    /** Режим запуска по ограничению reconciliation_runs: расписание или оператор. */
    public enum Mode {
        SCHEDULED,
        MANUAL
    }

    private static final Logger log = LoggerFactory.getLogger(ReconciliationRunner.class);
    private static final int MAX_ERROR_MESSAGE_LENGTH = 4000;

    private final TransactionTemplate transaction;
    private final ReconciliationRepository repository;
    private final EmulatorReconciliationClient client;
    private final ResultProcessingService processingService;
    private final Clock clock;
    private final ReconciliationProperties properties;

    public ReconciliationRunner(PlatformTransactionManager transactionManager,
                                ReconciliationRepository repository,
                                EmulatorReconciliationClient client,
                                ResultProcessingService processingService,
                                Clock clock,
                                ReconciliationProperties properties) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.client = client;
        this.processingService = processingService;
        this.clock = clock;
        this.properties = properties;
    }

    /**
     * Выполняет запуск сверки и возвращает его представление. Ручной запуск
     * требует оператора (ограничение V2), расписание — без оператора. Ожидание
     * курсорной блокировки: расписание — без ограничения, ручной запуск — до
     * manualLockTimeout, по истечении CursorLockTimeoutException (HTTP 409).
     */
    public ReconciliationRunView run(Mode mode, UUID operatorId) {
        if ((mode == Mode.MANUAL) != (operatorId != null)) {
            throw new IllegalArgumentException("Ручной запуск требует оператора, запуск расписания — без оператора");
        }
        UUID runId = UUID.randomUUID();
        OffsetDateTime startedAt = now();
        Progress progress = new Progress();
        try {
            return transaction.execute(status -> executeRun(runId, mode, operatorId, startedAt, progress));
        } catch (CursorLockTimeoutException e) {
            throw e;
        } catch (RuntimeException failure) {
            return recordFailure(runId, mode, operatorId, startedAt, progress, failure);
        }
    }

    private ReconciliationRunView executeRun(UUID runId, Mode mode, UUID operatorId,
                                             OffsetDateTime startedAt, Progress progress) {
        Duration lockTimeout = mode == Mode.MANUAL ? properties.manualLockTimeout() : Duration.ZERO;
        long cursorBefore = repository.lockCursor(lockTimeout);
        progress.cursorBefore = cursorBefore;
        progress.cursor = cursorBefore;
        repository.insertRun(runId, mode.name(), operatorId, startedAt, cursorBefore);

        int pages = 0;
        boolean hasMore = true;
        while (hasMore && pages < properties.maxPagesPerRun()) {
            EmulatorReconciliationClient.FetchOutcome outcome =
                    client.fetch(progress.cursor, properties.pageLimit());
            if (outcome instanceof EmulatorReconciliationClient.FetchOutcome.Failure failure) {
                throw new ReconciliationFetchException(failure.detail());
            }
            EmulatorReconciliationClient.FetchOutcome.Page page =
                    (EmulatorReconciliationClient.FetchOutcome.Page) outcome;
            if (page.items().isEmpty() && page.hasMore()) {
                throw new ReconciliationFetchException(
                        "Протокол сверки нарушен: пустая страница с hasMore = true");
            }
            long pageCursor = progress.cursor;
            for (EmulatorReconciliationClient.Item item : page.items()) {
                applyItem(runId, item, progress);
                if (item.sequence() != null) {
                    pageCursor = Math.max(pageCursor, item.sequence());
                }
            }
            // nextCursor контрактно не меньше последнего sequence страницы;
            // max защищает курсор от отката при любом ответе.
            pageCursor = Math.max(pageCursor, page.nextCursor());
            progress.cursor = pageCursor;
            hasMore = page.hasMore();
            pages++;
        }
        if (hasMore) {
            log.info("Запуск сверки {} остановлен предохранителем страниц ({}); "
                    + "продолжение — следующим запуском с курсора {}", runId, pages, progress.cursor);
        }

        OffsetDateTime finishedAt = now();
        repository.advanceCursor(progress.cursor, finishedAt);
        repository.completeRun(runId, finishedAt, progress.cursor, progress.cursor,
                progress.fetched, progress.inserted, progress.duplicates, progress.findings);
        List<ReconciliationRunView.Discrepancy> discrepancies = repository.findingsForRun(runId).stream()
                .map(row -> new ReconciliationRunView.Discrepancy(
                        row.type(), row.businessTaskId(), row.resultId(), row.detail()))
                .toList();
        return new ReconciliationRunView(runId, startedAt, finishedAt, "COMPLETED",
                Long.toString(progress.cursor), progress.fetched, discrepancies);
    }

    private void applyItem(UUID runId, EmulatorReconciliationClient.Item item, Progress progress) {
        ResultProcessingService.Acceptance acceptance = processingService.receive(item.rawJson(), runId);
        progress.fetched++;
        ResultProcessingService.Classification classification = acceptance.classification();
        if (classification == null) {
            throw new IllegalStateException("Обработчик результата не классифицировал сообщение сверки");
        }
        switch (classification) {
            case RESTORED -> {
                progress.inserted++;
                progress.findings++;
            }
            case INSERTED -> progress.inserted++;
            case DUPLICATE -> progress.duplicates++;
            case UNKNOWN_TASK -> progress.findings++;
            case MALFORMED -> {
                // Повреждённое сообщение уже записано в реестр входящих ошибок;
                // курсор проходит дальше, чтобы не перечитывать его каждым запуском.
            }
        }
    }

    /**
     * Запись FAILED после отката прогона — отдельной транзакцией: применённого
     * прогресса нет (new_cursor = NULL, счётчики применения нулевые), курсор не
     * откатывается и не продвигается. Сбой самой записи не маскирует исходный.
     */
    private ReconciliationRunView recordFailure(UUID runId, Mode mode, UUID operatorId,
                                                OffsetDateTime startedAt, Progress progress,
                                                RuntimeException failure) {
        OffsetDateTime finishedAt = now();
        long cursorBefore = progress.cursorBefore == null ? 0 : progress.cursorBefore;
        String errorMessage = sanitize(failure);
        try {
            repository.insertFailedRun(runId, mode.name(), operatorId, startedAt, finishedAt,
                    cursorBefore, Math.max(progress.cursor, cursorBefore), progress.fetched, errorMessage);
        } catch (RuntimeException recordFailure) {
            log.warn("Запись FAILED-запуска сверки {} не сохранена: {}", runId,
                    recordFailure.getClass().getSimpleName());
        }
        log.warn("Запуск сверки {} завершился FAILED: {}", runId, errorMessage);
        return new ReconciliationRunView(runId, startedAt, finishedAt, "FAILED",
                Long.toString(cursorBefore), progress.fetched, List.of());
    }

    private String sanitize(RuntimeException failure) {
        String detail;
        if (failure instanceof ReconciliationFetchException) {
            detail = failure.getMessage();
        } else {
            String message = failure.getMessage();
            detail = "Временный сбой сверки: " + failure.getClass().getSimpleName()
                    + (message == null || message.isBlank() ? "" : " " + message.replaceAll("[\\r\\n]+", " "));
        }
        return detail.length() <= MAX_ERROR_MESSAGE_LENGTH
                ? detail : detail.substring(0, MAX_ERROR_MESSAGE_LENGTH);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** Изменяемый прогресс прогона: переживает откат транзакции для FAILED-записи. */
    private static final class Progress {
        private Long cursorBefore;
        private long cursor;
        private int fetched;
        private int inserted;
        private int duplicates;
        private int findings;
    }
}
