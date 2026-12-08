package com.secreate.emulator.callback;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Исполнение доставок результата основному backend: создание автоматической
 * команды планировщика и одна транзакция на попытку. Каждая попытка сохраняется
 * в delivery_attempt; delivery_status результата обновляется только после
 * успешного HTTP-ответа. Автоматическая доставка повторно проверяет, что
 * результат всё ещё подлежит автодоставке (не занят ручным release), а при
 * успехе дублирует факт в external_audit (RESULT_DELIVERED, actor SYSTEM).
 * Ручные попытки (release владельца) не пишут RESULT_DELIVERED: авторство
 * ручной доставки фиксируется записью RESULTS_RELEASED при создании команды.
 */
@Component
public class CallbackDeliveryExecutor {

    static final String PRESET_NORMAL = "NORMAL";

    public static final RowMapper<PendingDeliveryResult> DELIVERY_ROW_MAPPER = new RowMapper<>() {
        @Override
        public PendingDeliveryResult mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new PendingDeliveryResult(
                    rs.getLong("seq"),
                    (UUID) rs.getObject("result_id"),
                    (UUID) rs.getObject("business_task_id"),
                    (UUID) rs.getObject("origin_operation_id"),
                    rs.getString("source"),
                    rs.getString("outcome"),
                    rs.getString("payload_json"),
                    rs.getString("error_message"),
                    rs.getObject("occurred_at", OffsetDateTime.class),
                    (UUID) rs.getObject("correlation_id"),
                    rs.getString("delivery_mode"),
                    rs.getString("delivery_status"));
        }
    };

    public static final String DELIVERY_SELECT = """
            SELECT r.seq, r.result_id, r.source, r.outcome, r.payload::text AS payload_json,
                   r.error_message, r.occurred_at, r.correlation_id, r.delivery_mode, r.delivery_status,
                   t.business_task_id, io.operation_id AS origin_operation_id
            FROM result r
            JOIN external_task t ON t.id = r.task_id
            LEFT JOIN incoming_operation io ON io.id = r.origin_operation_id
            """;

    private final JdbcTemplate jdbcTemplate;
    private final MainBackendCallbackClient callbackClient;

    public CallbackDeliveryExecutor(JdbcTemplate jdbcTemplate, MainBackendCallbackClient callbackClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.callbackClient = callbackClient;
    }

    /**
     * Команда автоматической доставки на один цикл планировщика: снапшот
     * упорядоченного списка result_id в порядке возрастания seq; автор SYSTEM.
     */
    @Transactional
    public long createAutomaticCommand(List<UUID> orderedResultIds, String presetAtCommand) {
        String orderedIdsJson = toOrderedIdsJson(orderedResultIds);
        return jdbcTemplate.query("""
                        INSERT INTO delivery_command (kind, ordered_result_ids, created_at,
                                                      created_by_owner_account_id, preset_at_command)
                        VALUES ('AUTOMATIC', ?::jsonb, now(), NULL, ?)
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                orderedIdsJson, presetAtCommand).get(0);
    }

    /**
     * Одна попытка доставки результата в рамках команды. Автоматические
     * попытки пропускают результат, если он перестал подлежать автодоставке
     * (уже доставлен или занят другим правилом); ручные попытки выполняются
     * всегда — намеренный дубль владельца допустим в любом состоянии.
     */
    @Transactional
    public AttemptOutcome attempt(long commandId, int position, PendingDeliveryResult snapshot,
                                  boolean automatic, String presetAtCommand) {
        if (automatic && !stillAutomaticDeliverable(snapshot.seq())) {
            return AttemptOutcome.skip();
        }
        CallbackHttpResult httpResult = callbackClient.send(snapshot);
        insertAttempt(commandId, position, snapshot.seq(), snapshot.correlationId(), httpResult);
        if (httpResult.success()) {
            markDelivered(snapshot.seq());
            if (automatic) {
                recordAutomaticDeliveryAudit(snapshot.seq(), presetAtCommand);
            }
            return AttemptOutcome.successAt(httpResult.finishedAt());
        }
        return AttemptOutcome.failure(httpResult.errorMessage());
    }

    private boolean stillAutomaticDeliverable(long seq) {
        List<String> state = jdbcTemplate.query("""
                        SELECT r.delivery_mode || '|' || r.delivery_status AS mode_status,
                               (r.delivery_status = 'SCHEDULED_DELAY' AND r.scheduled_delivery_at <= now()) AS due,
                               (SELECT active_preset FROM scenario_state WHERE id = 1) AS active_preset
                        FROM result r
                        WHERE r.seq = ?
                        FOR UPDATE
                        """,
                (rs, rowNum) -> rs.getString("mode_status") + "|" + rs.getBoolean("due") + "|"
                        + rs.getString("active_preset"),
                seq);
        if (state.isEmpty()) {
            return false;
        }
        String[] parts = state.get(0).split("\\|");
        String mode = parts[0];
        String status = parts[1];
        boolean due = Boolean.parseBoolean(parts[2]);
        String activePreset = parts[3];
        if (!"AUTOMATIC".equals(mode)) {
            return false;
        }
        return "PENDING".equals(status)
                || ("SCHEDULED_DELAY".equals(status) && due)
                || ("HELD".equals(status) && PRESET_NORMAL.equals(activePreset));
    }

    private void insertAttempt(long commandId, int position, long resultSeq, UUID correlationId,
                               CallbackHttpResult httpResult) {
        jdbcTemplate.update("""
                        INSERT INTO delivery_attempt (delivery_command_id, position_in_command, result_seq,
                                                      status, started_at, finished_at, http_status, error_message,
                                                      correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                commandId, position, resultSeq,
                httpResult.success() ? "SUCCESS" : "FAILURE",
                httpResult.startedAt(), httpResult.finishedAt(), httpResult.httpStatus(),
                httpResult.errorMessage(), correlationId);
    }

    private void markDelivered(long seq) {
        jdbcTemplate.update("UPDATE result SET delivery_status = 'DELIVERED' WHERE seq = ? AND delivery_status <> 'DELIVERED'", seq);
    }

    /**
     * Аудит автоматической доставки: actor SYSTEM (CHECK внешнего аудита
     * допускает для него только RESULT_DELIVERED и не даёт ссылок на результат
     * или команду, поэтому связь фиксируется в details).
     */
    private void recordAutomaticDeliveryAudit(long resultSeq, String presetAtCommand) {
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, result_seq, delivery_command_id, details)
                        VALUES (now(), 'RESULT_DELIVERED', 'SYSTEM', NULL, ?, NULL, NULL,
                                jsonb_build_object('resultSeq', ?))
                        """, presetAtCommand, resultSeq);
    }

    static String toOrderedIdsJson(List<UUID> orderedResultIds) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < orderedResultIds.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(orderedResultIds.get(i)).append('"');
        }
        return json.append(']').toString();
    }

    /**
     * Итог попытки для вызывающего кода: доставлено (с временем), пропущено
     * (автодоставка уже не требуется) или зафиксирована ошибка.
     */
    public record AttemptOutcome(boolean delivered, boolean skipped, OffsetDateTime deliveredAt,
                                 String errorMessage) {

        public static AttemptOutcome successAt(OffsetDateTime deliveredAt) {
            return new AttemptOutcome(true, false, deliveredAt, null);
        }

        public static AttemptOutcome skip() {
            return new AttemptOutcome(false, true, null, null);
        }

        public static AttemptOutcome failure(String errorMessage) {
            return new AttemptOutcome(false, false, null, errorMessage);
        }
    }
}
