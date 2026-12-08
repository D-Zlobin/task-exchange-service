package com.secreate.backend.task.command.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к данным команды создания заданий: tasks, delivery_queue,
 * creation_keys, task_history, users. Только вставка и точечное чтение;
 * обновления бизнес-полей нет.
 */
public class TaskCommandRepository {

    /**
     * Стабильный seed hashtextextended, отличающий advisory-блокировки
     * создания заданий от прочих блокировок проекта.
     */
    private static final long ADVISORY_LOCK_SEED = 202_602_02L;

    private final JdbcTemplate jdbc;

    public TaskCommandRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UUID> findUserIdByLogin(String login) {
        return jdbc.query("SELECT id FROM users WHERE login = ?",
                rs -> rs.next() ? Optional.of(rs.getObject("id", UUID.class)) : Optional.<UUID>empty(),
                login);
    }

    /**
     * Транзакционная advisory-блокировка по паре (инициатор, ключ):
     * сериализует параллельные повторы создания, держится до коммита/отката.
     */
    public void acquireCreationLock(UUID initiatorId, String idempotencyKey) {
        String lockName = initiatorId + "\u0001" + idempotencyKey;
        jdbc.query(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, ?))");
            ps.setString(1, lockName);
            ps.setLong(2, ADVISORY_LOCK_SEED);
            return ps;
        }, rs -> null);
    }

    public Optional<CreationKeyRow> findCreationKey(UUID initiatorId, String idempotencyKey) {
        return jdbc.query(
                "SELECT request_hash, business_task_id FROM creation_keys "
                        + "WHERE initiator_id = ? AND idempotency_key = ?",
                rs -> rs.next()
                        ? Optional.of(new CreationKeyRow(rs.getString("request_hash"),
                        rs.getObject("business_task_id", UUID.class)))
                        : Optional.<CreationKeyRow>empty(),
                initiatorId, idempotencyKey);
    }

    /**
     * Состояние задания-источника исправленной копии: владелец и актуальное
     * состояние обмена. Чужое задание по этому запросу не отличимо от
     * несуществующего — раскрытие чужих идентификаторов не происходит.
     */
    public Optional<OriginTaskState> findOriginTaskState(UUID businessTaskId) {
        return jdbc.query(
                "SELECT t.initiator_id, q.exchange_state, q.last_error_class "
                        + "FROM tasks t LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id "
                        + "WHERE t.business_task_id = ?",
                rs -> rs.next()
                        ? Optional.of(new OriginTaskState(
                        rs.getObject("initiator_id", UUID.class),
                        rs.getString("exchange_state"),
                        rs.getString("last_error_class")))
                        : Optional.<OriginTaskState>empty(),
                businessTaskId);
    }

    public void insertTask(UUID businessTaskId, UUID initiatorId, String title, String description,
                           UUID originBusinessTaskId, OffsetDateTime createdAt) {
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, "
                        + "origin_business_task_id, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                businessTaskId, initiatorId, title, description, originBusinessTaskId, Timestamp.from(createdAt.toInstant()));
    }

    /**
     * Исходный элемент очереди: PENDING_SEND, attempt_count = 0,
     * next_attempt_at = NULL (отправка ещё не запланирована планировщиком).
     */
    public void insertInitialQueueEntry(UUID businessTaskId, OffsetDateTime now) {
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, 'PENDING_SEND', NULL, 0, ?)",
                businessTaskId, Timestamp.from(now.toInstant()));
    }

    public void insertCreationKey(UUID initiatorId, String idempotencyKey, String requestHash,
                                  UUID businessTaskId, OffsetDateTime createdAt) {
        jdbc.update("INSERT INTO creation_keys (initiator_id, idempotency_key, request_hash, "
                        + "business_task_id, created_at) VALUES (?, ?, ?, ?, ?)",
                initiatorId, idempotencyKey, requestHash, businessTaskId, Timestamp.from(createdAt.toInstant()));
    }

    public void insertHistoryEvent(UUID businessTaskId, String eventType, OffsetDateTime occurredAt,
                                   UUID actorId, String detailJson) {
        jdbc.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, "
                        + "actor_id, detail) VALUES (?, ?, ?, 'USER', ?, CAST(? AS jsonb))",
                businessTaskId, eventType, Timestamp.from(occurredAt.toInstant()), actorId, detailJson);
    }

    public record CreationKeyRow(String requestHash, UUID businessTaskId) {
    }

    public record OriginTaskState(UUID initiatorId, String exchangeState, String lastErrorClass) {
    }
}
