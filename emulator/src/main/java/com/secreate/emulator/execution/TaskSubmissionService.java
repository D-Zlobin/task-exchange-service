package com.secreate.emulator.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.secreate.emulator.api.SubmitExternalTaskRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.UUID;

/**
 * Приём внешнего задания и однократное бизнес-исполнение.
 *
 * Каждый запрос с новым operationId оставляет отдельную запись операции, даже
 * если задание уже исполнено. Уникальность business_task_id обеспечивается
 * upsert внешнего задания, параллельные доставки одного задания сериализуются
 * advisory lock на транзакцию, а повторное исполнение исключается проверкой
 * журнала исполнений (UNIQUE(execution.task_id) — ограничение БД). Счётчик
 * исполнений — число записей этой БД и не зависит от основной.
 *
 * Реализован базовый пресет NORMAL: задание принимается и успешно исполняется
 * один раз; результат сохраняется для будущего callback/сверки со статусом
 * доставки PENDING (планировщик доставки и callback не реализуются на этом
 * шаге). Повторная доставка после исполнения подтверждает приём новой
 * операцией без второго исполнения и результата.
 */
@Service
public class TaskSubmissionService {

    static final String PRESET_NORMAL = "NORMAL";
    static final String OUTCOME_ACCEPTED = "ACCEPTED";

    private static final String TASK_STATUS_EXECUTION_SUCCEEDED = "EXECUTION_SUCCEEDED";
    private static final String RESULT_SOURCE_EXECUTION = "EXECUTION";
    private static final String RESULT_OUTCOME_SUCCESS = "SUCCESS";
    private static final String DELIVERY_MODE_AUTOMATIC = "AUTOMATIC";
    private static final String DELIVERY_STATUS_PENDING = "PENDING";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbcTemplate;

    public TaskSubmissionService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public SubmissionReceipt submit(SubmitExternalTaskRequest request) {
        String activePreset = requireNormalPreset();
        long taskId = upsertTask(request);
        lockTask(taskId);
        Long operationRecordId = insertOperationIfAbsent(request, taskId, activePreset);
        if (operationRecordId == null) {
            return receiptForAlreadyRecordedOperation(request);
        }
        if (executionExists(taskId)) {
            return SubmissionReceipt.accepted(request.businessTaskId(), request.operationId());
        }
        runSingleExecution(request, taskId, operationRecordId, activePreset);
        return SubmissionReceipt.accepted(request.businessTaskId(), request.operationId());
    }

    private String requireNormalPreset() {
        String activePreset = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
        if (!PRESET_NORMAL.equals(activePreset)) {
            throw new UnsupportedScenarioException(activePreset);
        }
        return activePreset;
    }

    /**
     * Внешнее задание создаётся при первом корректно идентифицированном
     * контакте; повторные операции того же business_task_id запись не
     * создают, исходные бизнес-поля неизменны.
     */
    private long upsertTask(SubmitExternalTaskRequest request) {
        List<Long> inserted = jdbcTemplate.query("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status,
                                                   temporary_failure_count)
                        VALUES (?, ?, ?, now(), 'NOT_ACCEPTED', 0)
                        ON CONFLICT (business_task_id) DO NOTHING
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                request.businessTaskId(), request.title(), request.description());
        if (!inserted.isEmpty()) {
            return inserted.get(0);
        }
        return jdbcTemplate.queryForObject(
                "SELECT id FROM external_task WHERE business_task_id = ?", Long.class, request.businessTaskId());
    }

    /**
     * Сериализация параллельных доставок одного задания: блокировка
     * pg_advisory_xact_lock удерживается до конца транзакции.
     */
    private void lockTask(long taskId) {
        jdbcTemplate.execute((ConnectionCallback<Object>) connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                statement.setLong(1, taskId);
                statement.execute();
            }
            return null;
        });
    }

    /**
     * Одна запись операции на каждый корректно идентифицированный запрос;
     * повтор той же физической доставки (тот же operationId) записей не
     * добавляет и просто подтверждает приём.
     */
    private Long insertOperationIfAbsent(SubmitExternalTaskRequest request, long taskId, String activePreset) {
        List<Long> inserted = jdbcTemplate.query("""
                        INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, active_preset,
                                                        request_payload, correlation_id)
                        VALUES (?, ?, now(), 'ACCEPTED', ?, ?::jsonb, ?)
                        ON CONFLICT (operation_id) DO NOTHING
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                request.operationId(), taskId, activePreset, requestPayloadJson(request), request.correlationId());
        return inserted.isEmpty() ? null : inserted.get(0);
    }

    private SubmissionReceipt receiptForAlreadyRecordedOperation(SubmitExternalTaskRequest request) {
        String outcome = jdbcTemplate.queryForObject(
                "SELECT outcome FROM incoming_operation WHERE operation_id = ?",
                String.class, request.operationId());
        if (OUTCOME_ACCEPTED.equals(outcome)) {
            return SubmissionReceipt.accepted(request.businessTaskId(), request.operationId());
        }
        throw new IllegalStateException("Повтор операции с неподдержанным на текущем шаге исходом: " + outcome);
    }

    private boolean executionExists(long taskId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution WHERE task_id = ?", Long.class, taskId);
        return count != null && count > 0;
    }

    /**
     * Базовое успешное исполнение пресета NORMAL: одна запись исполнения,
     * первичный результат с сохранённым JSON payload, occurredAt и монотонным
     * sequence; внешнее задание получает фактический статус исполнения и
     * ссылку на актуальный результат одной транзакцией.
     */
    private void runSingleExecution(SubmitExternalTaskRequest request, long taskId, long operationRecordId,
                                    String activePreset) {
        jdbcTemplate.update("""
                        INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome)
                        VALUES (?, ?, now(), now(), ?)
                        """,
                taskId, operationRecordId, RESULT_OUTCOME_SUCCESS);
        List<Long> sequences = jdbcTemplate.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            occurred_at, created_at, created_under_preset, correlation_id,
                                            delivery_mode, delivery_status)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, now(), now(), ?, ?, ?, ?)
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                UUID.randomUUID(), taskId, operationRecordId, RESULT_SOURCE_EXECUTION, RESULT_OUTCOME_SUCCESS,
                successPayloadJson(), activePreset, request.correlationId(),
                DELIVERY_MODE_AUTOMATIC, DELIVERY_STATUS_PENDING);
        jdbcTemplate.update("UPDATE external_task SET status = ?, latest_result_seq = ? WHERE id = ?",
                TASK_STATUS_EXECUTION_SUCCEEDED, sequences.get(0), taskId);
    }

    private String requestPayloadJson(SubmitExternalTaskRequest request) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("businessTaskId", request.businessTaskId().toString());
        payload.put("operationId", request.operationId().toString());
        payload.put("title", request.title());
        payload.put("description", request.description());
        if (request.correlationId() != null) {
            payload.put("correlationId", request.correlationId().toString());
        }
        return payload.toString();
    }

    private String successPayloadJson() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("processed", true);
        return payload.toString();
    }
}
