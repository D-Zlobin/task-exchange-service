package com.secreate.backend.integration.delivery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Тик планировщика сохранённой очереди: забирает готовые записи
 * (PENDING_SEND без запланированного времени и созревшие PENDING_RETRY),
 * отправляет их и журналирует каждую попытку. Сбой тика не останавливает
 * расписание; необработанные записи остаются в очереди и переживают перезапуск.
 */
public class DeliveryScheduler {

    private static final Logger log = LoggerFactory.getLogger(DeliveryScheduler.class);

    private final DeliveryProcessor processor;

    public DeliveryScheduler(DeliveryProcessor processor) {
        this.processor = processor;
    }

    @Scheduled(
            fixedDelayString = "${secreate.delivery.scheduler-delay:1000}",
            initialDelayString = "${secreate.delivery.scheduler-initial-delay:1000}")
    public void tick() {
        try {
            int processed = processor.processDue();
            if (processed > 0) {
                log.debug("Планировщик доставки обработал {} записей очереди", processed);
            }
        } catch (RuntimeException e) {
            log.warn("Тик планировщика доставки завершился сбоем; очередь сохранена", e);
        }
    }
}
