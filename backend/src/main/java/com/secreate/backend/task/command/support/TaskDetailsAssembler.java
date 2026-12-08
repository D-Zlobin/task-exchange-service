package com.secreate.backend.task.command.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.task.command.api.TaskDetails;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Сборка карточки задания из сохранённых фактов: tasks (приём, исходное
 * задание, указатель актуального результата), delivery_queue (постоянная
 * ошибка содержимого), manual_closures, последняя received_results.
 * Пользовательский статус вычисляется из фактов, а не хранится отдельно.
 */
public class TaskDetailsAssembler {

    private static final String ACTION_REQUIRED = "ACTION_REQUIRED";
    private static final String PERMANENT_CONTENT = "PERMANENT_CONTENT";

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public TaskDetailsAssembler(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public TaskDetails assemble(UUID businessTaskId) {
        TaskRow task = loadTask(businessTaskId);
        QueueRow queue = loadQueue(businessTaskId);
        Optional<ManualCloseRow> manualClose = loadManualClose(businessTaskId);
        Optional<ResultRow> actualResult = task.latestReceivedResultId() == null
                ? Optional.empty()
                : loadResult(task.latestReceivedResultId());

        boolean permanentlyRejected = ACTION_REQUIRED.equals(queue.exchangeState())
                && PERMANENT_CONTENT.equals(queue.lastErrorClass());

        boolean actuallySucceeded = actualResult
                .map(row -> "SUCCESS".equals(row.outcome()))
                .orElse(false);

        TaskDetails.UserStatus userStatus;
        if (task.acceptedAt() != null) {
            userStatus = TaskDetails.UserStatus.DONE;
        } else if (permanentlyRejected) {
            userStatus = TaskDetails.UserStatus.ACTION_REQUIRED;
        } else if (actuallySucceeded) {
            userStatus = TaskDetails.UserStatus.DONE;
        } else if (manualClose.isPresent()) {
            userStatus = TaskDetails.UserStatus.CLOSED_BY_OPERATOR;
        } else {
            userStatus = TaskDetails.UserStatus.SENDING;
        }

        TaskDetails.RequiredAction requiredAction = permanentlyRejected
                ? new TaskDetails.RequiredAction(
                TaskDetails.RequiredAction.RequiredActionType.CORRECTED_COPY_REQUIRED,
                "Требуется исправленная копия: внешний сервис отклонил содержимое задания.")
                : new TaskDetails.RequiredAction(
                TaskDetails.RequiredAction.RequiredActionType.NONE, null);

        TaskDetails.ActualResult result = actualResult
                .map(row -> toActualResult(row))
                .orElseGet(() -> new TaskDetails.ActualResult(
                        TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED, null, null));

        return new TaskDetails(
                task.businessTaskId(),
                task.title(),
                task.description(),
                task.createdAt(),
                task.initiatorLogin(),
                task.originBusinessTaskId(),
                userStatus,
                new TaskDetails.Acceptance(task.acceptedAt() != null, task.acceptedAt()),
                requiredAction,
                result,
                manualClose.map(row -> new TaskDetails.ManualClose(
                        row.closedByLogin(), row.closedAt(), row.reason())).orElse(null));
    }

    private TaskDetails.ActualResult toActualResult(ResultRow row) {
        if ("SUCCESS".equals(row.outcome())) {
            return new TaskDetails.ActualResult(
                    TaskDetails.ActualResult.ActualOutcome.SUCCESS, parsePayload(row.payloadJson()), null);
        }
        return new TaskDetails.ActualResult(
                TaskDetails.ActualResult.ActualOutcome.FAILURE, null, row.errorMessage());
    }

    private JsonNode parsePayload(String payloadJson) {
        if (payloadJson == null) {
            return null;
        }
        try {
            return json.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private TaskRow loadTask(UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT t.business_task_id, t.title, t.description, t.created_at, t.origin_business_task_id, "
                        + "t.accepted_at, t.latest_received_result_id, u.login AS initiator_login "
                        + "FROM tasks t JOIN users u ON u.id = t.initiator_id WHERE t.business_task_id = ?",
                (rs, rowNum) -> new TaskRow(
                        rs.getObject("business_task_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("origin_business_task_id", UUID.class),
                        rs.getObject("accepted_at", OffsetDateTime.class),
                        (Long) rs.getObject("latest_received_result_id"),
                        rs.getString("initiator_login")),
                businessTaskId);
    }

    private QueueRow loadQueue(UUID businessTaskId) {
        return jdbc.query(
                "SELECT exchange_state, last_error_class FROM delivery_queue WHERE business_task_id = ?",
                rs -> rs.next()
                        ? new QueueRow(rs.getString("exchange_state"), rs.getString("last_error_class"))
                        : new QueueRow("PENDING_SEND", null),
                businessTaskId);
    }

    private Optional<ManualCloseRow> loadManualClose(UUID businessTaskId) {
        return jdbc.query(
                "SELECT mc.reason, mc.closed_at, u.login AS closed_by_login FROM manual_closures mc "
                        + "JOIN users u ON u.id = mc.closed_by WHERE mc.business_task_id = ?",
                rs -> rs.next()
                        ? Optional.of(new ManualCloseRow(rs.getString("reason"),
                        rs.getObject("closed_at", OffsetDateTime.class),
                        rs.getString("closed_by_login")))
                        : Optional.<ManualCloseRow>empty(),
                businessTaskId);
    }

    private Optional<ResultRow> loadResult(long receivedResultId) {
        return jdbc.query(
                "SELECT outcome, payload::text AS payload_json, error_message FROM received_results WHERE id = ?",
                rs -> rs.next()
                        ? Optional.of(new ResultRow(rs.getString("outcome"),
                        rs.getString("payload_json"),
                        rs.getString("error_message")))
                        : Optional.<ResultRow>empty(),
                receivedResultId);
    }

    private record TaskRow(UUID businessTaskId, String title, String description, OffsetDateTime createdAt,
                           UUID originBusinessTaskId, OffsetDateTime acceptedAt, Long latestReceivedResultId,
                           String initiatorLogin) {
    }

    private record QueueRow(String exchangeState, String lastErrorClass) {
    }

    private record ManualCloseRow(String reason, OffsetDateTime closedAt, String closedByLogin) {
    }

    private record ResultRow(String outcome, String payloadJson, String errorMessage) {
    }
}
