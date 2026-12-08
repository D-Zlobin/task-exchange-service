package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.faults.ScenarioPreset;
import com.secreate.emulator.management.audit.ExternalAuditJournal;
import com.secreate.emulator.management.auth.OwnerAccount;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Атомарное создание исправленного результата: одна транзакция фиксирует новую
 * запись result (source = CORRECTED, новый result_id и seq), ссылку внешнего
 * задания на актуальный результат, запись внешнего аудита
 * CORRECTED_RESULT_CREATED и резерв Idempotency-Key с сохранённым ответом.
 * Прежние результаты, операции и журнал исполнений не изменяются, запись
 * execution не создаётся — счётчик бизнес-исполнений не растёт. Гонка двух
 * одинаковых ключей разрешается откатом по уникальному ограничению ключа:
 * проигравшая транзакция не оставляет ни результата, ни ложного аудита.
 *
 * Правило доставки задаёт активный пресет, а исполняют его существующие
 * сервисы: MANUAL_RESULT_DELIVERY сохраняет результат MANUAL/PENDING до ручного
 * release владельца, LOST_RESPONSE_AFTER_EXECUTION удерживает callback
 * (AUTOMATIC/HELD до выбора NORMAL), DELAYED_RESULT_10S планирует автодоставку
 * через 10 секунд часами БД, остальные пресеты — обычная автодоставка
 * (AUTOMATIC/PENDING ближайшим циклом планировщика).
 */
@Component
public class CorrectedResultJournal {

    static final String ENDPOINT_RESULT_CREATE = "RESULT_CREATE";

    private static final String CODE_NOT_FOUND = "NOT_FOUND";
    private static final String CODE_CONFLICT = "CONFLICT";

    private static final String SOURCE_CORRECTED = "CORRECTED";
    private static final String OUTCOME_FAILURE = "FAILURE";
    private static final String TASK_STATUS_EXECUTION_SUCCEEDED = "EXECUTION_SUCCEEDED";
    private static final String TASK_STATUS_EXECUTION_FAILED = "EXECUTION_FAILED";
    private static final String DELIVERY_MODE_AUTOMATIC = "AUTOMATIC";
    private static final String DELIVERY_MODE_MANUAL = "MANUAL";
    private static final String DELIVERY_STATUS_PENDING = "PENDING";
    private static final String DELIVERY_STATUS_SCHEDULED_DELAY = "SCHEDULED_DELAY";
    private static final String DELIVERY_STATUS_HELD = "HELD";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ExternalAuditJournal auditJournal;

    public CorrectedResultJournal(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper,
                                  ExternalAuditJournal auditJournal) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.auditJournal = auditJournal;
    }

    @Transactional
    public CreatedResultView create(OwnerAccount owner, String idempotencyKey, String requestHash,
                                    UUID businessTaskId, String outcome, String payloadJson,
                                    String errorMessage, OffsetDateTime occurredAtUtc) {
        long taskId = lockTask(businessTaskId);
        if (!executionExists(taskId)) {
            throw new CorrectedResultException(409, CODE_CONFLICT,
                    "Бизнес-исполнение задания ещё не завершено: исправленный результат допускается "
                            + "только после завершённого успешного или неуспешного исполнения");
        }
        String activePreset = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
        DeliveryPlan delivery = deliveryPlan(ScenarioPreset.fromCode(activePreset));
        UUID resultId = UUID.randomUUID();
        List<Long> sequences = jdbcTemplate.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            correlation_id, delivery_mode, delivery_status, scheduled_delivery_at,
                                            created_by_owner_account_id)
                        VALUES (?, ?, NULL, ?, ?, ?::jsonb, ?, ?, now(), ?, NULL, ?, ?,
                                CASE WHEN ? THEN now() + interval '10 seconds' ELSE NULL END, ?)
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                resultId, taskId, SOURCE_CORRECTED, outcome, payloadJson, errorMessage,
                occurredAtUtc, activePreset, delivery.mode(), delivery.status(), delivery.delayed(), owner.id());
        long seq = sequences.get(0);
        // Внешнее задание ссылается на актуальный результат (последний по seq),
        // его состояние следует исходу актуального результата (emulator-db §4.3);
        // прежние результаты и журнал исполнений при этом не изменяются.
        jdbcTemplate.update("UPDATE external_task SET status = ?, latest_result_seq = ? WHERE id = ?",
                OUTCOME_FAILURE.equals(outcome) ? TASK_STATUS_EXECUTION_FAILED : TASK_STATUS_EXECUTION_SUCCEEDED,
                seq, taskId);
        auditJournal.recordCorrectedResultCreated(owner.id(), activePreset, seq);
        CreatedResultView view = new CreatedResultView(
                resultId, businessTaskId, outcome, SOURCE_CORRECTED, occurredAtUtc, seq);
        jdbcTemplate.update("""
                        INSERT INTO idempotency_key (endpoint, key, owner_account_id, request_hash,
                                                     response_snapshot, created_result_seq, created_command_id,
                                                     created_at)
                        VALUES (?, ?, ?, ?, ?::jsonb, ?, NULL, now())
                        """,
                ENDPOINT_RESULT_CREATE, idempotencyKey, owner.id(), requestHash, writeSnapshot(view), seq);
        return view;
    }

    /**
     * Сериализация параллельных действий над одним заданием той же advisory
     * блокировкой, что и приём внешних операций; отсутствующее задание — 404.
     */
    private long lockTask(UUID businessTaskId) {
        List<Long> found = jdbcTemplate.query(
                "SELECT id FROM external_task WHERE business_task_id = ?",
                (rs, rowNum) -> rs.getLong(1), businessTaskId);
        if (found.isEmpty()) {
            throw new CorrectedResultException(404, CODE_NOT_FOUND,
                    "Задание с указанным businessTaskId не найдено");
        }
        long taskId = found.get(0);
        jdbcTemplate.execute((ConnectionCallback<Object>) connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                statement.setLong(1, taskId);
                statement.execute();
            }
            return null;
        });
        return taskId;
    }

    /** Исправленный результат допускается только после завершённого исполнения (успешного или нет). */
    private boolean executionExists(long taskId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution WHERE task_id = ?", Long.class, taskId);
        return count != null && count > 0;
    }

    private DeliveryPlan deliveryPlan(ScenarioPreset activePreset) {
        return switch (activePreset) {
            case MANUAL_RESULT_DELIVERY ->
                    new DeliveryPlan(DELIVERY_MODE_MANUAL, DELIVERY_STATUS_PENDING, false);
            case LOST_RESPONSE_AFTER_EXECUTION ->
                    new DeliveryPlan(DELIVERY_MODE_AUTOMATIC, DELIVERY_STATUS_HELD, false);
            case DELAYED_RESULT_10S ->
                    new DeliveryPlan(DELIVERY_MODE_AUTOMATIC, DELIVERY_STATUS_SCHEDULED_DELAY, true);
            default -> new DeliveryPlan(DELIVERY_MODE_AUTOMATIC, DELIVERY_STATUS_PENDING, false);
        };
    }

    private String writeSnapshot(CreatedResultView view) {
        try {
            return objectMapper.writeValueAsString(view);
        } catch (Exception exception) {
            throw new IllegalStateException("Ответ создания исправленного результата не сериализуется", exception);
        }
    }

    /** Правило доставки нового результата: режим, начальный статус и признак отложенной автодоставки. */
    private record DeliveryPlan(String mode, String status, boolean delayed) {
    }
}