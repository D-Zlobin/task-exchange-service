package com.secreate.backend.integration.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Тик автоматической сверки (по умолчанию каждые 5 секунд,
 * secreate.reconciliation.scheduler-delay и отдельный scheduler-initial-delay).
 * Пропущенный callback восстанавливается без действий владельца; сбой тика не
 * останавливает расписание — FAILED-запуск уже зафиксирован, следующий тик
 * повторит диапазон с сохранённого курсора.
 */
public class ReconciliationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);

    private final ReconciliationRunner runner;

    public ReconciliationScheduler(ReconciliationRunner runner) {
        this.runner = runner;
    }

    @Scheduled(
            fixedDelayString = "${secreate.reconciliation.scheduler-delay:5000}",
            initialDelayString = "${secreate.reconciliation.scheduler-initial-delay:5000}")
    public void tick() {
        try {
            ReconciliationRunView view = runner.run(ReconciliationRunner.Mode.SCHEDULED, null);
            if (!"COMPLETED".equals(view.status())) {
                log.warn("Плановая сверка {} завершилась со статусом {}", view.runId(), view.status());
            } else if (view.fetchedResults() > 0) {
                log.debug("Плановая сверка {} прочитала {} результатов",
                        view.runId(), view.fetchedResults());
            }
        } catch (RuntimeException e) {
            log.warn("Тик планировщика сверки завершился сбоем; курсор сохранён", e);
        }
    }
}
