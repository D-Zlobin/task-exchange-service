package com.secreate.emulator.callback;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Планировщик автоматических callback-доставок: каждый цикл подбирает
 * сохранённые результаты, ожидающие доставки (PENDING, наступившая
 * SCHEDULED_DELAY, HELD при активном NORMAL), создаёт одну команду
 * доставки с снапшотом порядка (возрастание seq) и исполняет попытки по
 * очереди. Ошибки и недоступность основного backend не теряются: попытка
 * фиксируется как FAILURE, результат остаётся в очереди и подбирается
 * следующими циклами, включая циклы после перезапуска. Результаты
 * delivery_mode = MANUAL планировщик не трогает — они ждут ручного release
 * владельца.
 */
@Component
public class ResultDeliveryDispatcher {

    private static final int BATCH_LIMIT = 100;

    private final JdbcTemplate jdbcTemplate;
    private final CallbackDeliveryExecutor executor;
    private final boolean enabled;

    public ResultDeliveryDispatcher(JdbcTemplate jdbcTemplate, CallbackDeliveryExecutor executor,
                                    @Value("${CALLBACK_DISPATCH_ENABLED:true}") boolean enabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.executor = executor;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${CALLBACK_DISPATCH_INTERVAL_MS:1000}")
    public void dispatchDueResults() {
        if (!enabled) {
            return;
        }
        String activePreset = currentPreset();
        List<PendingDeliveryResult> candidates = jdbcTemplate.query("""
                        SELECT r.seq, r.result_id, r.source, r.outcome, r.payload::text AS payload_json,
                               r.error_message, r.occurred_at, r.correlation_id, r.delivery_mode, r.delivery_status,
                               t.business_task_id, io.operation_id AS origin_operation_id
                        FROM result r
                        JOIN external_task t ON t.id = r.task_id
                        LEFT JOIN incoming_operation io ON io.id = r.origin_operation_id
                        WHERE r.delivery_mode = 'AUTOMATIC'
                          AND (r.delivery_status = 'PENDING'
                               OR (r.delivery_status = 'SCHEDULED_DELAY' AND r.scheduled_delivery_at <= now())
                               OR (r.delivery_status = 'HELD' AND ? = 'NORMAL'))
                        ORDER BY r.seq ASC
                        LIMIT ?
                        """,
                CallbackDeliveryExecutor.DELIVERY_ROW_MAPPER, activePreset, BATCH_LIMIT);
        if (candidates.isEmpty()) {
            return;
        }
        long commandId = executor.createAutomaticCommand(
                candidates.stream().map(PendingDeliveryResult::resultId).toList(), activePreset);
        for (int position = 0; position < candidates.size(); position++) {
            executor.attempt(commandId, position, candidates.get(position), true, activePreset);
        }
    }

    private String currentPreset() {
        return jdbcTemplate.queryForObject("SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
    }
}
