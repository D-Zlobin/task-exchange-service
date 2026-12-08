package com.secreate.emulator.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.secreate.emulator.api.SubmitExternalTaskRequest;
import com.secreate.emulator.faults.ScenarioPreset;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Транзакционные эффекты приёма внешнего задания по активному пресету.
 *
 * Каждый запрос с новым operationId оставляет отдельную запись операции, даже
 * если бизнес-задание уже исполнено; повтор того же operationId возвращает
 * записанный исход без изменений. Уникальность business_task_id обеспечивается
 * upsert внешнего задания, параллельные доставки одного задания сериализуются
 * advisory lock на транзакцию, повторное исполнение исключается проверкой
 * журнала исполнений (UNIQUE(execution.task_id)).
 *
 * Все восемь пресетов (docs/spec/04-emulator-contract.md §«Фиксированные
 * пресеты»): NORMAL — одно успешное исполнение; UNAVAILABLE — временная 503 без
 * исполнения; THREE_TEMPORARY_FAILURES — первые три операции задания получают
 * 503 по сохраняемому счётчику, затем обработка по NORMAL; для уже исполненного
 * задания операции лишь журналируются; LOST_RESPONSE_AFTER_EXECUTION —
 * исполнение и результат сохраняются, синхронный ответ удерживается, callback
 * удерживается записью со статусом HELD до выбора NORMAL; переключение пресета
 * не отменяет запланированные события; PERMANENT_CONTENT_REJECTION — постоянный
 * отказ 422 до исполнения; EXECUTION_FAILURE — одно исполнение с фактической
 * ошибкой и результатом FAILURE; DELAYED_RESULT_10S — результат сохраняется
 * сразу со статусом SCHEDULED_DELAY и планом created_at + 10 с;
 * MANUAL_RESULT_DELIVERY — результат сохраняется без callback
 * (delivery_mode = MANUAL, PENDING) до ручной доставки владельцем.
 *
 * Счётчик временных отказов external_task.temporary_failure_count растёт на
 * каждую журналируемую временную ошибку 503 и не сбрасывается после перезапуска.
 *
 * HTTP-ответ формируется сервисом приёма уже вне транзакции: к моменту ошибок
 * пресетов журнальные записи зафиксированы.
 */
@Service
public class TaskSubmissionProcessor {

    static final int TEMPORARY_FAILURE_THRESHOLD = 3;

    private static final String OUTCOME_ACCEPTED = "ACCEPTED";
    private static final String OUTCOME_TEMPORARY_ERROR = "TEMPORARY_ERROR";
    private static final String OUTCOME_PERMANENT_REJECTION = "PERMANENT_REJECTION";

    private static final String ERROR_TEMPORARILY_UNAVAILABLE = "TEMPORARILY_UNAVAILABLE";
    private static final String MESSAGE_TEMPORARILY_UNAVAILABLE =
            "Внешний сервис временно недоступен, повторите попытку позже";
    private static final String ERROR_PERMANENT_REJECTION = "PERMANENT_CONTENT_REJECTION";
    private static final String MESSAGE_PERMANENT_REJECTION =
            "Содержимое задания отклонено внешним сервисом";

    private static final String TASK_STATUS_NOT_ACCEPTED = "NOT_ACCEPTED";
    private static final String TASK_STATUS_REJECTED_CONTENT = "REJECTED_CONTENT";
    private static final String TASK_STATUS_EXECUTION_SUCCEEDED = "EXECUTION_SUCCEEDED";
    private static final String TASK_STATUS_EXECUTION_FAILED = "EXECUTION_FAILED";

    private static final String RESULT_SOURCE_EXECUTION = "EXECUTION";
    private static final String RESULT_OUTCOME_SUCCESS = "SUCCESS";
    private static final String RESULT_OUTCOME_FAILURE = "FAILURE";
    private static final String DELIVERY_MODE_AUTOMATIC = "AUTOMATIC";
    private static final String DELIVERY_MODE_MANUAL = "MANUAL";
    private static final String DELIVERY_STATUS_PENDING = "PENDING";
    private static final String DELIVERY_STATUS_SCHEDULED_DELAY = "SCHEDULED_DELAY";
    private static final String DELIVERY_STATUS_HELD = "HELD";

    private static final long DELAYED_DELIVERY_SECONDS = 10;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbcTemplate;

    public TaskSubmissionProcessor(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public SubmissionOutcome process(SubmitExternalTaskRequest request) {
        ScenarioPreset activePreset = ScenarioPreset.fromCode(jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class));
        long taskId = upsertTask(request);
        lockTask(taskId);
        Plan plan = plan(request, taskId, activePreset);
        Long operationRecordId = insertOperationIfAbsent(plan);
        if (operationRecordId == null) {
            return recordedOutcome(request);
        }
        applyEffects(plan, operationRecordId);
        return plan.outcome();
    }

    /**
     * Решение по новой операции строго до журнальных записей: исход операции
     * зависит не только от пресета, но и от состояния задания (исполнённое
     * задание лишь журналируется без второго исполнения; под
     * THREE_TEMPORARY_FAILURES оно также не получает новые временные отказы;
     * счётчик меньше трёх — временная ошибка, иначе обработка по NORMAL).
     */
    private Plan plan(SubmitExternalTaskRequest request, long taskId, ScenarioPreset activePreset) {
        return switch (activePreset) {
            case NORMAL -> acceptingPlan(request, taskId, activePreset, ExecutionKind.SUCCESS, false);
            case UNAVAILABLE -> Plan.temporaryRejection(request, taskId, activePreset);
            case THREE_TEMPORARY_FAILURES -> {
                if (executionExists(taskId)) {
                    yield Plan.accept(request, taskId, activePreset, ExecutionKind.ALREADY_EXECUTED, false);
                }
                if (temporaryFailureCount(taskId) < TEMPORARY_FAILURE_THRESHOLD) {
                    yield Plan.temporaryRejection(request, taskId, activePreset);
                }
                yield acceptingPlan(request, taskId, activePreset, ExecutionKind.SUCCESS, false);
            }
            case LOST_RESPONSE_AFTER_EXECUTION ->
                    acceptingPlan(request, taskId, activePreset, ExecutionKind.SUCCESS, true);
            case PERMANENT_CONTENT_REJECTION -> Plan.permanentRejection(request, taskId, activePreset);
            case EXECUTION_FAILURE -> acceptingPlan(request, taskId, activePreset, ExecutionKind.FAILURE, false);
            case DELAYED_RESULT_10S ->
                    acceptingPlan(request, taskId, activePreset, ExecutionKind.SUCCESS_DELAYED, false);
            case MANUAL_RESULT_DELIVERY ->
                    acceptingPlan(request, taskId, activePreset, ExecutionKind.SUCCESS_MANUAL, false);
        };
    }

    /**
     * План приёма: задание с уже записанным исполнением лишь подтверждает
     * приём новой операцией без второго исполнения и результата.
     */
    private Plan acceptingPlan(SubmitExternalTaskRequest request, long taskId, ScenarioPreset activePreset,
                               ExecutionKind kind, boolean responseLost) {
        if (executionExists(taskId)) {
            return Plan.accept(request, taskId, activePreset, ExecutionKind.ALREADY_EXECUTED, responseLost);
        }
        return Plan.accept(request, taskId, activePreset, kind, responseLost);
    }

    private void applyEffects(Plan plan, long operationRecordId) {
        if (plan.temporaryRejection()) {
            jdbcTemplate.update("""
                            UPDATE external_task
                            SET temporary_failure_count = temporary_failure_count + 1
                            WHERE id = ?
                            """,
                    plan.taskId());
            return;
        }
        if (plan.permanentRejection()) {
            jdbcTemplate.update("""
                            UPDATE external_task SET status = ?
                            WHERE id = ? AND NOT EXISTS (SELECT 1 FROM execution WHERE task_id = ?)
                            """,
                    TASK_STATUS_REJECTED_CONTENT, plan.taskId(), plan.taskId());
            return;
        }
        if (plan.executionKind() != ExecutionKind.ALREADY_EXECUTED) {
            runSingleExecution(plan, operationRecordId);
        }
    }

    private enum ExecutionKind {
        SUCCESS,
        SUCCESS_DELAYED,
        SUCCESS_MANUAL,
        FAILURE,
        ALREADY_EXECUTED
    }

    /**
     * План обработки операции: журнальная запись (исход, диагностика, снапшот
     * пресета, признак потери ответа) и эффекты (счётчик отказов, статус
     * отклонённого задания, однократное исполнение). Эффекты применяются только
     * если операция вставлена этой транзакцией.
     */
    private record Plan(
            SubmitExternalTaskRequest request,
            long taskId,
            ScenarioPreset activePreset,
            String operationOutcome,
            String errorCode,
            String errorMessage,
            boolean responseLost,
            ExecutionKind executionKind,
            SubmissionOutcome outcome) {

        static Plan accept(SubmitExternalTaskRequest request, long taskId, ScenarioPreset activePreset,
                           ExecutionKind kind, boolean responseLost) {
            return new Plan(request, taskId, activePreset, OUTCOME_ACCEPTED, null, null, responseLost, kind,
                    responseLost ? SubmissionOutcome.ACCEPTED_RESPONSE_LOST : SubmissionOutcome.ACCEPTED);
        }

        static Plan temporaryRejection(SubmitExternalTaskRequest request, long taskId, ScenarioPreset activePreset) {
            return new Plan(request, taskId, activePreset, OUTCOME_TEMPORARY_ERROR,
                    ERROR_TEMPORARILY_UNAVAILABLE, MESSAGE_TEMPORARILY_UNAVAILABLE, false, null,
                    SubmissionOutcome.TEMPORARILY_UNAVAILABLE);
        }

        static Plan permanentRejection(SubmitExternalTaskRequest request, long taskId, ScenarioPreset activePreset) {
            return new Plan(request, taskId, activePreset, OUTCOME_PERMANENT_REJECTION,
                    ERROR_PERMANENT_REJECTION, MESSAGE_PERMANENT_REJECTION, false, null,
                    SubmissionOutcome.PERMANENTLY_REJECTED);
        }

        boolean temporaryRejection() {
            return outcome == SubmissionOutcome.TEMPORARILY_UNAVAILABLE;
        }

        boolean permanentRejection() {
            return outcome == SubmissionOutcome.PERMANENTLY_REJECTED;
        }
    }

    /**
     * Однократное бизнес-исполнение: одна запись execution, первичный результат
     * с сохранённым содержимым и монотонным sequence; внешнее задание получает
     * фактический статус исполнения и ссылку на актуальный результат одной
     * транзакцией. Статус доставки результата сохранённым полями
     * delivery_mode/delivery_status/scheduled_delivery_at задаёт правило для
     * будущего callback-диспетчера: обычная автодоставка, отложенная на 10 с,
     * удержание до выбора NORMAL или ожидание ручной доставки владельцем.
     */
    private void runSingleExecution(Plan plan, long operationRecordId) {
        ExecutionKind kind = plan.executionKind();
        String executionOutcome = kind == ExecutionKind.FAILURE ? RESULT_OUTCOME_FAILURE : RESULT_OUTCOME_SUCCESS;
        String failureReason = kind == ExecutionKind.FAILURE
                ? "Бизнес-исполнение задания завершилось ошибкой" : null;
        jdbcTemplate.update("""
                        INSERT INTO execution (task_id, trigger_operation_id, started_at, completed_at, outcome,
                                               failure_reason)
                        VALUES (?, ?, now(), now(), ?, ?)
                        """,
                plan.taskId(), operationRecordId, executionOutcome, failureReason);
        OffsetDateTime scheduledDeliveryAt = kind == ExecutionKind.SUCCESS_DELAYED
                ? OffsetDateTime.now(ZoneOffset.UTC).plusSeconds(DELAYED_DELIVERY_SECONDS)
                : null;
        List<Long> sequences = jdbcTemplate.query("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset, correlation_id,
                                            delivery_mode, delivery_status, scheduled_delivery_at)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, now(), now(), ?, ?, ?, ?, ?)
                        RETURNING seq
                        """,
                (rs, rowNum) -> rs.getLong(1),
                UUID.randomUUID(), plan.taskId(), operationRecordId, RESULT_SOURCE_EXECUTION,
                executionOutcome, successPayloadJson(kind), failureReason,
                plan.activePreset().name(), plan.request().correlationId(),
                deliveryMode(kind), deliveryStatus(plan), scheduledDeliveryAt);
        String taskStatus = kind == ExecutionKind.FAILURE
                ? TASK_STATUS_EXECUTION_FAILED : TASK_STATUS_EXECUTION_SUCCEEDED;
        jdbcTemplate.update("UPDATE external_task SET status = ?, latest_result_seq = ? WHERE id = ?",
                taskStatus, sequences.get(0), plan.taskId());
    }

    private String deliveryMode(ExecutionKind kind) {
        return kind == ExecutionKind.SUCCESS_MANUAL ? DELIVERY_MODE_MANUAL : DELIVERY_MODE_AUTOMATIC;
    }

    private String deliveryStatus(Plan plan) {
        if (plan.responseLost()) {
            return DELIVERY_STATUS_HELD;
        }
        return plan.executionKind() == ExecutionKind.SUCCESS_DELAYED
                ? DELIVERY_STATUS_SCHEDULED_DELAY
                : DELIVERY_STATUS_PENDING;
    }

    private String successPayloadJson(ExecutionKind kind) {
        if (kind == ExecutionKind.FAILURE) {
            return null;
        }
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("processed", true);
        return payload.toString();
    }

    /**
     * Повтор физической доставки (тот же operationId): возвращает записанный
     * исход — включая отказы пресетов — без второго исполнения и без
     * изменения счётчиков.
     */
    private SubmissionOutcome recordedOutcome(SubmitExternalTaskRequest request) {
        List<RecordedOperation> recorded = jdbcTemplate.query("""
                        SELECT outcome, sync_response_lost FROM incoming_operation WHERE operation_id = ?
                        """,
                (rs, rowNum) -> new RecordedOperation(rs.getString(1), rs.getBoolean(2)), request.operationId());
        if (recorded.isEmpty()) {
            throw new IllegalStateException("Операция не найдена после конфликта вставки: " + request.operationId());
        }
        RecordedOperation operation = recorded.get(0);
        if (OUTCOME_TEMPORARY_ERROR.equals(operation.outcome())) {
            return SubmissionOutcome.TEMPORARILY_UNAVAILABLE;
        }
        if (OUTCOME_PERMANENT_REJECTION.equals(operation.outcome())) {
            return SubmissionOutcome.PERMANENTLY_REJECTED;
        }
        return operation.responseLost() ? SubmissionOutcome.ACCEPTED_RESPONSE_LOST : SubmissionOutcome.ACCEPTED;
    }

    private record RecordedOperation(String outcome, boolean responseLost) {
    }

    /**
     * Внешнее задание создаётся при первом корректно идентифицированном
     * контакте — включая временную ошибку 503; повторные операции того же
     * business_task_id запись не создают, исходные бизнес-поля неизменны.
     */
    private long upsertTask(SubmitExternalTaskRequest request) {
        List<Long> inserted = jdbcTemplate.query("""
                        INSERT INTO external_task (business_task_id, title, description, created_at, status,
                                                   temporary_failure_count)
                        VALUES (?, ?, ?, now(), ?, 0)
                        ON CONFLICT (business_task_id) DO NOTHING
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                request.businessTaskId(), request.title(), request.description(), TASK_STATUS_NOT_ACCEPTED);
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
     * Одна запись операции на каждый корректно идентифицированный запрос:
     * исход операции (включая отказы пресетов) и снапшот активного пресета
     * фиксируются одной вставкой с понятной диагностикой без секретов.
     * Параллельный повтор того же operationId журнальных записей не добавляет.
     */
    private Long insertOperationIfAbsent(Plan plan) {
        List<Long> inserted = jdbcTemplate.query("""
                        INSERT INTO incoming_operation (operation_id, task_id, received_at, outcome, error_code,
                                                        error_message, sync_response_lost, active_preset,
                                                        request_payload, correlation_id)
                        VALUES (?, ?, now(), ?, ?, ?, ?, ?, ?::jsonb, ?)
                        ON CONFLICT (operation_id) DO NOTHING
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                plan.request().operationId(), plan.taskId(), plan.operationOutcome(), plan.errorCode(),
                plan.errorMessage(), plan.responseLost(), plan.activePreset().name(),
                requestPayloadJson(plan.request()), plan.request().correlationId());
        return inserted.isEmpty() ? null : inserted.get(0);
    }

    private boolean executionExists(long taskId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution WHERE task_id = ?", Long.class, taskId);
        return count != null && count > 0;
    }

    private int temporaryFailureCount(long taskId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT temporary_failure_count FROM external_task WHERE id = ?", Integer.class, taskId);
        return count == null ? 0 : count;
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
}
