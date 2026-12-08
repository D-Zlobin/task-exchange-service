package com.secreate.backend.operator.actions;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к данным ручных действий оператора: блокировки строк задания и
 * очереди, ключи действий action_keys, ручное закрытие manual_closures,
 * переходы состояния обмена и события истории. Все методы вызываются внутри
 * одной транзакции действия. Порядок блокировок — сначала tasks, затем
 * delivery_queue: он совпадает с обработчиком результатов (t → q), а
 * планировщик доставки блокирует строки только через SKIP LOCKED и никогда
 * не ждёт, поэтому цикла ожидания не возникает (main-db §6.2–§6.4).
 */
public class OperatorTaskActionRepository {

    /** Существующая запись ручного закрытия: первая причина, автор и время. */
    public record ClosureRow(String reason, String reasonNorm, UUID closedBy, OffsetDateTime closedAt) {
    }

    /** Ранее применённый ключ действия с хэшом канонического тела. */
    public record ActionKeyRow(long id, String requestHash) {
    }

    private final JdbcTemplate jdbc;

    public OperatorTaskActionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UUID> findUserIdByLogin(String login) {
        return jdbc.query("SELECT id FROM users WHERE login = ?",
                rs -> rs.next() ? Optional.of(rs.getObject("id", UUID.class)) : Optional.empty(), login);
    }

    /** Блокировка строки задания: сериализует действия с callback, сверкой и другими действиями. */
    public boolean lockTaskRow(UUID businessTaskId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement(
                            "SELECT 1 FROM tasks WHERE business_task_id = ? FOR UPDATE");
                    ps.setObject(1, businessTaskId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    /** Блокировка строки очереди под уже удерживаемой строкой задания. */
    public boolean lockQueueRow(UUID businessTaskId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement(
                            "SELECT 1 FROM delivery_queue WHERE business_task_id = ? FOR UPDATE");
                    ps.setObject(1, businessTaskId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    /**
     * Исход актуального фактического результата по указателю
     * tasks.latest_received_result_id; пусто — результата ещё нет. Читается
     * под блокировкой строки задания, поэтому конкурентный callback либо уже
     * закоммичен и виден, либо дождётся завершения действия.
     */
    public Optional<String> findActualOutcome(UUID businessTaskId) {
        return jdbc.query("SELECT rr.outcome FROM tasks t "
                        + "JOIN received_results rr ON rr.id = t.latest_received_result_id "
                        + "WHERE t.business_task_id = ?",
                rs -> rs.next() ? Optional.of(rs.getString("outcome")) : Optional.empty(), businessTaskId);
    }

    public Optional<ClosureRow> findManualClosure(UUID businessTaskId) {
        return jdbc.query("SELECT reason, reason_norm, closed_by, closed_at FROM manual_closures "
                        + "WHERE business_task_id = ?",
                rs -> rs.next()
                        ? Optional.of(new ClosureRow(rs.getString("reason"), rs.getString("reason_norm"),
                        rs.getObject("closed_by", UUID.class),
                        rs.getObject("closed_at", OffsetDateTime.class)))
                        : Optional.empty(),
                businessTaskId);
    }

    public Optional<ActionKeyRow> findActionKey(UUID actorId, String action, UUID subjectTaskId,
                                                String idempotencyKey) {
        return jdbc.query("SELECT id, request_hash FROM action_keys WHERE actor_id = ? AND action = ? "
                        + "AND subject_task_id = ? AND subject_error_id IS NULL AND idempotency_key = ?",
                rs -> rs.next()
                        ? Optional.of(new ActionKeyRow(rs.getLong("id"), rs.getString("request_hash")))
                        : Optional.empty(),
                actorId, action, subjectTaskId, idempotencyKey);
    }

    public void insertActionKey(UUID actorId, String action, UUID subjectTaskId, String idempotencyKey,
                                String requestHash, String resultRefJson, OffsetDateTime createdAt) {
        jdbc.update("INSERT INTO action_keys (actor_id, action, subject_task_id, subject_error_id, "
                        + "idempotency_key, request_hash, result_ref, created_at) "
                        + "VALUES (?, ?, ?, NULL, ?, ?, CAST(? AS jsonb), ?)",
                actorId, action, subjectTaskId, idempotencyKey, requestHash, resultRefJson,
                Timestamp.from(createdAt.toInstant()));
    }

    public void insertManualClosure(UUID businessTaskId, String reason, String reasonNorm,
                                    UUID closedBy, OffsetDateTime closedAt) {
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                businessTaskId, reason, reasonNorm, closedBy, Timestamp.from(closedAt.toInstant()));
    }

    /**
     * Ручной retry: сохраняет триггер (V5), который DeliveryProcessor потребляет
     * немедленной отправкой в той же транзакции действия (main-db §6.2).
     */
    public void scheduleManualRetry(UUID businessTaskId, UUID operatorId, OffsetDateTime now) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'PENDING_SEND', next_attempt_at = ?, "
                        + "pending_trigger = 'MANUAL_RETRY', pending_operator_id = ?, updated_at = ? "
                        + "WHERE business_task_id = ?",
                Timestamp.from(now.toInstant()), operatorId, Timestamp.from(now.toInstant()), businessTaskId);
    }

    /**
     * Ручное закрытие: задание покидает активную очередь, отложенный ручной
     * триггер снимается — отправок после подтверждённого закрытия нет
     * (main-db §6.3). Приём поздних результатов не затрагивается.
     */
    public void applyManualClosure(UUID businessTaskId, OffsetDateTime now) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'MANUALLY_CLOSED', next_attempt_at = NULL, "
                        + "pending_trigger = NULL, pending_operator_id = NULL, updated_at = ? "
                        + "WHERE business_task_id = ?",
                Timestamp.from(now.toInstant()), businessTaskId);
    }

    /** Событие истории от имени оператора (actor_kind = USER). */
    public void insertHistoryEvent(UUID businessTaskId, String eventType, OffsetDateTime occurredAt,
                                   UUID actorId, String reason, String detailJson) {
        jdbc.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, "
                        + "actor_id, reason, detail) VALUES (?, ?, ?, 'USER', ?, ?, CAST(? AS jsonb))",
                businessTaskId, eventType, Timestamp.from(occurredAt.toInstant()), actorId, reason, detailJson);
    }
}
