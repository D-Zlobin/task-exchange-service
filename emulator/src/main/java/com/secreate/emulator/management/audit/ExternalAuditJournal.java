package com.secreate.emulator.management.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Единый обработчик append-only внешнего аудита эмулятора (WP-04-05).
 *
 * Все записи external_audit создаются только здесь: смена пресета
 * (SCENARIO_CHANGED), создание исправленного результата
 * (CORRECTED_RESULT_CREATED, используется WP-04-10), команда доставки
 * результатов (RESULTS_RELEASED) и фактическая автоматическая доставка
 * (RESULT_DELIVERED). Каждая запись содержит реального автора (учётную запись
 * владельца для USER-действий, SYSTEM — для автоматической доставки), время,
 * снапшот активного пресета и ссылки на связанные результат/команду доставки;
 * упорядоченный список resultId команды release сохраняется в details.
 *
 * Основной backend в записи не участвует и не может подменить авторство.
 * Методы выполняются в транзакции вызывающего кода, поэтому бизнес-действие и
 * его аудит фиксируются атомарно; повтор идемпотентной команды не доходит до
 * журнала и не создаёт ложных записей. Журнал только пополняется: операций
 * изменения и удаления записей нет ни здесь, ни в пользовательских API.
 */
@Component
public class ExternalAuditJournal {

    static final String ACTION_SCENARIO_CHANGED = "SCENARIO_CHANGED";
    static final String ACTION_CORRECTED_RESULT_CREATED = "CORRECTED_RESULT_CREATED";
    static final String ACTION_RESULTS_RELEASED = "RESULTS_RELEASED";
    static final String ACTION_RESULT_DELIVERED = "RESULT_DELIVERED";

    private static final String ACTOR_KIND_USER = "USER";
    private static final String ACTOR_KIND_SYSTEM = "SYSTEM";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ExternalAuditJournal(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /** Смена пресета владельцем: прежний пресет — снапшот, новый — preset_to. */
    public void recordScenarioChanged(long ownerAccountId, String presetAtAction, String presetTo) {
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, preset_to)
                        VALUES (now(), ?, ?, ?, ?, ?)
                        """,
                ACTION_SCENARIO_CHANGED, ACTOR_KIND_USER, ownerAccountId, presetAtAction, presetTo);
    }

    /**
     * Создание исправленного результата владельцем (WP-04-10): ссылка на новую
     * запись result, прежние результаты и исполнения не затрагиваются.
     */
    public void recordCorrectedResultCreated(long ownerAccountId, String presetAtAction, long resultSeq) {
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, result_seq)
                        VALUES (now(), ?, ?, ?, ?, ?)
                        """,
                ACTION_CORRECTED_RESULT_CREATED, ACTOR_KIND_USER, ownerAccountId, presetAtAction, resultSeq);
    }

    /**
     * Команда ручного release: ссылка на команду доставки и упорядоченный
     * список resultId (включая намеренные дубли) в details.
     */
    public void recordResultsReleased(long ownerAccountId, String presetAtAction, long deliveryCommandId,
                                      List<UUID> orderedResultIds) {
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, delivery_command_id, details)
                        VALUES (now(), ?, ?, ?, ?, ?, ?::jsonb)
                        """,
                ACTION_RESULTS_RELEASED, ACTOR_KIND_USER, ownerAccountId, presetAtAction, deliveryCommandId,
                releasedDetailsJson(orderedResultIds));
    }

    /**
     * Фактическая автоматическая доставка результата основному backend:
     * автор SYSTEM, ссылки на результат и команду автоматической доставки.
     */
    public void recordResultDelivered(long resultSeq, long deliveryCommandId, String presetAtAction) {
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, result_seq, delivery_command_id, details)
                        VALUES (now(), ?, ?, NULL, ?, ?, ?, jsonb_build_object('resultSeq', ?))
                        """,
                ACTION_RESULT_DELIVERED, ACTOR_KIND_SYSTEM, presetAtAction, resultSeq, deliveryCommandId,
                resultSeq);
    }

    private String releasedDetailsJson(List<UUID> orderedResultIds) {
        ObjectNode details = objectMapper.createObjectNode();
        ArrayNode resultIds = details.putArray("resultIds");
        orderedResultIds.forEach(id -> resultIds.add(id.toString()));
        return details.toString();
    }
}
