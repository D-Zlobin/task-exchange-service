package com.secreate.backend.integration.delivery;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к данным исходящей доставки: выборка готовых записей очереди
 * с блокировкой PostgreSQL, журнал delivery_operations и переходы состояния
 * обмена. Все методы вызываются внутри транзакции обработки записи: блокировка
 * SELECT ... FOR UPDATE SKIP LOCKED сериализует конкурентных воркеров, а
 * перепроверка состояния под ней гарантирует отсутствие отправок после
 * подтверждённого ручного закрытия (main-db §6.3).
 */
public class DeliveryQueueRepository {

    /**
     * Запись очереди, заблокированная для физической отправки. pendingTrigger
     * и pendingOperatorId — сохранённый ручной триггер WP-03-10: NOT NULL,
     * когда отправку запросил оператор (MANUAL_RETRY), NULL для планировщика.
     */
    public record ClaimedEntry(UUID businessTaskId, String title, String description, int attemptCount,
                               String pendingTrigger, UUID pendingOperatorId) {

        /** Триггер журнальной записи операции: ручной повтор либо планировщик. */
        public String operationTrigger() {
            return pendingTrigger != null ? pendingTrigger : "SCHEDULER";
        }
    }

    public record OperationIds(UUID operationId, UUID correlationId) {
    }

    private final JdbcTemplate jdbc;

    public DeliveryQueueRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Следущая готовая запись: PENDING_SEND с next_attempt_at = NULL считается
     * готовой (решение координатора, README №77), PENDING_RETRY — только после
     * наступления next_attempt_at. Записи с ручным закрытием не выбираются.
     * SKIP LOCKED: параллельные воркеры не ждут друг друга и не берут одну
     * запись дважды; строки очереди и задания блокируются до коммита.
     */
    public Optional<ClaimedEntry> claimNextDue(OffsetDateTime now) {
        return jdbc.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT q.business_task_id, q.attempt_count, q.pending_trigger, q.pending_operator_id, "
                            + "t.title, t.description "
                            + "FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id "
                            + "WHERE q.exchange_state IN ('PENDING_SEND', 'PENDING_RETRY') "
                            + "AND (q.next_attempt_at IS NULL OR q.next_attempt_at <= ?) "
                            + "AND NOT EXISTS (SELECT 1 FROM manual_closures mc "
                            + "WHERE mc.business_task_id = q.business_task_id) "
                            + "ORDER BY q.next_attempt_at ASC NULLS FIRST, q.business_task_id ASC "
                            + "LIMIT 1 FOR UPDATE OF q, t SKIP LOCKED");
            ps.setTimestamp(1, Timestamp.from(now.toInstant()));
            return ps;
        }, rs -> rs.next()
                ? Optional.of(new ClaimedEntry(
                rs.getObject("business_task_id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                rs.getInt("attempt_count"),
                rs.getString("pending_trigger"),
                rs.getObject("pending_operator_id", UUID.class)))
                : Optional.<ClaimedEntry>empty());
    }

    /** Захват конкретной ручной отправки в уже сериализованной транзакции действия. */
    public Optional<ClaimedEntry> claimManualRetry(UUID businessTaskId, OffsetDateTime now) {
        return jdbc.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT q.business_task_id, q.attempt_count, q.pending_trigger, q.pending_operator_id, "
                            + "t.title, t.description "
                            + "FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id "
                            + "WHERE q.business_task_id = ? AND q.exchange_state = 'PENDING_SEND' "
                            + "AND q.pending_trigger = 'MANUAL_RETRY' "
                            + "AND (q.next_attempt_at IS NULL OR q.next_attempt_at <= ?) "
                            + "AND NOT EXISTS (SELECT 1 FROM manual_closures mc "
                            + "WHERE mc.business_task_id = q.business_task_id) "
                            + "FOR UPDATE OF q, t");
            ps.setObject(1, businessTaskId);
            ps.setTimestamp(2, Timestamp.from(now.toInstant()));
            return ps;
        }, rs -> rs.next()
                ? Optional.of(new ClaimedEntry(
                rs.getObject("business_task_id", UUID.class),
                rs.getString("title"),
                rs.getString("description"),
                rs.getInt("attempt_count"),
                rs.getString("pending_trigger"),
                rs.getObject("pending_operator_id", UUID.class)))
                : Optional.<ClaimedEntry>empty());
    }

    /**
     * Запись журнала физической отправки создаётся до HTTP-вызова в той же
     * транзакции, что и захват записи; итог дополняется при завершении (main-db §3.8).
     * trigger/operatorId берутся из сохранённого ручного триггера записи
     * очереди: 'MANUAL_RETRY' с автором для отправки по команде оператора,
     * 'SCHEDULER' без автора для автоматической (main-db §3.8, CHECK V2).
     */
    public void insertOperation(UUID operationId, UUID businessTaskId, int attemptNo,
                                OffsetDateTime sentAt, String requestPayload, UUID correlationId,
                                String trigger, UUID operatorId) {
        jdbc.update("INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                        + "operator_id, sent_at, request_payload, correlation_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
                operationId, businessTaskId, attemptNo, trigger, operatorId,
                Timestamp.from(sentAt.toInstant()), requestPayload, correlationId);
    }

    /**
     * Ручной триггер потребляется ровно одной физической отправкой в той же
     * транзакции: следующие автоматические повторы после временного сбоя снова
     * журналируются как SCHEDULER. Строка очереди уже заблокирована захватом.
     */
    public void consumePendingTrigger(UUID businessTaskId) {
        jdbc.update("UPDATE delivery_queue SET pending_trigger = NULL, pending_operator_id = NULL "
                + "WHERE business_task_id = ?", businessTaskId);
    }

    public void insertHistoryEvent(UUID businessTaskId, String eventType, OffsetDateTime occurredAt,
                                   UUID operationId, String detailJson) {
        jdbc.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, "
                        + "actor_id, operation_id, detail) VALUES (?, ?, ?, 'SYSTEM', NULL, ?, CAST(? AS jsonb))",
                businessTaskId, eventType, Timestamp.from(occurredAt.toInstant()), operationId, detailJson);
    }

    /** Подтверждение приёма: обмен в PENDING_RESULT, accepted_at пишется один раз. */
    public void applyAccepted(UUID businessTaskId, OffsetDateTime now, int newAttemptCount,
                              UUID operationId, String responsePayload, long durationMs) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'PENDING_RESULT', next_attempt_at = NULL, "
                        + "attempt_count = ?, last_error_class = NULL, last_error_at = NULL, updated_at = ? "
                        + "WHERE business_task_id = ?",
                newAttemptCount, Timestamp.from(now.toInstant()), businessTaskId);
        jdbc.update("UPDATE tasks SET accepted_at = COALESCE(accepted_at, ?) WHERE business_task_id = ?",
                Timestamp.from(now.toInstant()), businessTaskId);
        completeOperation(operationId, "ACCEPTED", responsePayload, null, null, durationMs);
        insertHistoryEvent(businessTaskId, "ACCEPTED", now, operationId, null);
    }

    /** Временная ошибка: обмен в PENDING_RETRY, следующая попытка по backoff. */
    public void applyTemporaryFailure(UUID businessTaskId, OffsetDateTime now, int newAttemptCount,
                                      OffsetDateTime nextAttemptAt, UUID operationId,
                                      String responseStatus, String responsePayload,
                                      String errorClass, String errorDetail, long durationMs) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'PENDING_RETRY', next_attempt_at = ?, "
                        + "attempt_count = ?, last_error_class = 'TEMPORARY', last_error_at = ?, updated_at = ? "
                        + "WHERE business_task_id = ?",
                Timestamp.from(nextAttemptAt.toInstant()), newAttemptCount,
                Timestamp.from(now.toInstant()), Timestamp.from(now.toInstant()), businessTaskId);
        completeOperation(operationId, responseStatus, responsePayload, errorClass, errorDetail, durationMs);
        insertHistoryEvent(businessTaskId, "TEMPORARY_FAILURE", now, operationId,
                "{\"errorClass\":\"" + errorClass + "\"}");
    }

    /** Постоянная ошибка содержимого: ACTION_REQUIRED, автоматические отправки останавливаются. */
    public void applyPermanentFailure(UUID businessTaskId, OffsetDateTime now, int newAttemptCount,
                                      UUID operationId, String responseStatus, String responsePayload,
                                      String errorClass, String errorDetail, long durationMs) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'ACTION_REQUIRED', next_attempt_at = NULL, "
                        + "attempt_count = ?, last_error_class = 'PERMANENT_CONTENT', last_error_at = ?, updated_at = ? "
                        + "WHERE business_task_id = ?",
                newAttemptCount, Timestamp.from(now.toInstant()), Timestamp.from(now.toInstant()), businessTaskId);
        completeOperation(operationId, responseStatus, responsePayload, errorClass, errorDetail, durationMs);
        insertHistoryEvent(businessTaskId, "PERMANENT_FAILURE", now, operationId,
                "{\"errorClass\":\"" + errorClass + "\"}");
    }

    private void completeOperation(UUID operationId, String responseStatus, String responsePayload,
                                   String errorClass, String errorDetail, long durationMs) {
        jdbc.update("UPDATE delivery_operations SET response_status = ?, response_payload = CAST(? AS jsonb), "
                        + "error_class = ?, error_detail = ?, duration_ms = ? WHERE operation_id = ?",
                responseStatus, responsePayload, errorClass, errorDetail, durationMs, operationId);
    }
}
