package com.secreate.backend.migration.history;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Поведенческие проверки task_history: USER/SYSTEM согласованы с автором, типы и
 * машинные токены ограничены CHECK, ссылки на операции доставки, результаты,
 * запуски сверки и входящие ошибки работают, хронология стабильна при добавлении
 * новых событий без изменения прежних.
 */
class V3TaskHistoryTest extends HistoryMigrationTestBase {

    private static final String[] EVENT_TYPES = {
            "TASK_CREATED", "QUEUED", "OPERATION_SENT", "ACCEPTED", "TEMPORARY_FAILURE",
            "PERMANENT_FAILURE", "RETRY_REQUESTED", "MANUALLY_CLOSED", "RESULT_RECEIVED",
            "RESULT_RECOVERED", "ERROR_RESOLVED"
    };

    @Test
    void allModelEventTypesAndBothActorKindsAreAccepted() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_initiator", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: все типы событий");
            OffsetDateTime base = OffsetDateTime.of(2026, 12, 7, 12, 0, 0, 0, ZoneOffset.UTC);

            for (int i = 0; i < EVENT_TYPES.length; i++) {
                String actorKind = i % 2 == 0 ? "SYSTEM" : "USER";
                UUID actor = "USER".equals(actorKind) ? initiator : null;
                insertHistory(c, taskId, EVENT_TYPES[i], base.plusSeconds(i), actorKind, actor,
                        i == EVENT_TYPES.length - 1 ? "решено оператором" : null, null);
            }

            assertThat(countRows(c, "task_history", "WHERE business_task_id = ?", taskId))
                    .isEqualTo(EVENT_TYPES.length);
        }
    }

    @Test
    void unknownEventTypeAndActorKindAreRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_enum_a", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: неизвестные токены");
            OffsetDateTime now = utcNow();
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertHistory(c, taskId, "TASK_EDITED", now, "SYSTEM", null, null, null));
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertHistory(c, taskId, "TASK_CREATED", now, "ROBOT", null, null, null));
        }
    }

    @Test
    void userEventRequiresActorAndSystemEventForbidsActor() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_actor_a", "INITIATOR");
            UUID operator = insertUser(c, "hist_actor_b", "OPERATOR");
            UUID taskId = insertTask(c, initiator, "История: субъект события");
            OffsetDateTime now = utcNow();

            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertHistory(c, taskId, "RETRY_REQUESTED", now, "USER", null, "без автора", null));
            expectSqlState(SQLSTATE_CHECK_VIOLATION,
                    () -> insertHistory(c, taskId, "QUEUED", now, "SYSTEM", operator, null, null));

            assertThatCode(() -> insertHistory(c, taskId, "RETRY_REQUESTED", now, "USER", operator,
                    "ручной повтор", null)).doesNotThrowAnyException();
            assertThatCode(() -> insertHistory(c, taskId, "QUEUED", now.plusSeconds(1), "SYSTEM", null, null,
                    "{\"nextAttemptAt\":\"2026-12-07T12:05:00Z\"}")).doesNotThrowAnyException();
        }
    }

    @Test
    void linksToV2EntitiesAndInboundErrorAreAccepted() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_links_a", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: связи с V2");
            UUID operationId = insertDeliveryOperation(c, taskId, 1);
            long receivedResultId = insertReceivedResult(c, taskId);
            UUID runId = insertReconciliationRun(c);
            long errorId = insertInboundError(c, "OPEN");

            long historyId = insertHistory(c, taskId, "ERROR_RESOLVED", utcNow(), "USER",
                    initiator, "повторная обработка успешна", null,
                    operationId, receivedResultId, errorId, runId);

            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT operation_id, received_result_id, inbound_error_id, run_id, reason "
                            + "FROM task_history WHERE id = ?")) {
                ps.setLong(1, historyId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getObject(1)).isEqualTo(operationId);
                    assertThat(rs.getLong(2)).isEqualTo(receivedResultId);
                    assertThat(rs.getLong(3)).isEqualTo(errorId);
                    assertThat(rs.getObject(4)).isEqualTo(runId);
                    assertThat(rs.getString(5)).isEqualTo("повторная обработка успешна");
                }
            }
        }
    }

    @Test
    void linksToUnknownEntitiesAreRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_fk_a", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: чужие связи");
            OffsetDateTime now = utcNow();

            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> insertHistory(
                    c, taskId, "OPERATION_SENT", now, "SYSTEM", null, null, null,
                    UUID.randomUUID(), null, null, null));
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> insertHistory(
                    c, taskId, "RESULT_RECEIVED", now, "SYSTEM", null, null, null,
                    null, Long.MAX_VALUE - 1, null, null));
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> insertHistory(
                    c, taskId, "ERROR_RESOLVED", now, "USER", initiator, "x", null,
                    null, null, Long.MAX_VALUE - 1, null));
            expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION, () -> insertHistory(
                    c, taskId, "RESULT_RECOVERED", now, "SYSTEM", null, null, null,
                    null, null, null, UUID.randomUUID()));
        }
    }

    @Test
    void historyIsAppendOnlyNewEventsDoNotRewritePreviousOnes() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_append_a", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: только добавление");
            OffsetDateTime sameTime = OffsetDateTime.of(2026, 12, 7, 10, 0, 0, 0, ZoneOffset.UTC);

            long firstId = insertHistory(c, taskId, "TASK_CREATED", sameTime, "USER", initiator, null, null);
            long secondId = insertHistory(c, taskId, "QUEUED", sameTime, "SYSTEM", null, null, null);

            // Прежнее событие не изменилось после добавления нового.
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT event_type, occurred_at, actor_kind, actor_id FROM task_history WHERE id = ?")) {
                ps.setLong(1, firstId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("TASK_CREATED");
                    assertThat(rs.getTimestamp(2, Calendar.getInstance(TimeZone.getTimeZone("UTC"))).toInstant())
                            .isEqualTo(sameTime.toInstant());
                    assertThat(rs.getString(3)).isEqualTo("USER");
                    assertThat(rs.getObject(4)).isEqualTo(initiator);
                }
            }

            // При равных occurred_at порядок хронологии определяется суррогатным id.
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM task_history WHERE business_task_id = ? ORDER BY occurred_at, id")) {
                ps.setObject(1, taskId);
                List<Long> ordered = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ordered.add(rs.getLong(1));
                    }
                }
                assertThat(ordered).containsExactly(firstId, secondId);
            }
        }
    }

    @Test
    void reasonAndDetailAreOptional() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, "hist_opt_a", "INITIATOR");
            UUID taskId = insertTask(c, initiator, "История: необязательные поля");
            assertThatCode(() -> insertHistory(c, taskId, "ACCEPTED", utcNow(), "SYSTEM", null, null, null))
                    .doesNotThrowAnyException();
        }
    }

    private long insertHistory(Connection c, UUID taskId, String eventType, OffsetDateTime occurredAt,
                               String actorKind, UUID actorId, String reason, String detailJson) throws SQLException {
        return insertHistory(c, taskId, eventType, occurredAt, actorKind, actorId, reason, detailJson,
                null, null, null, null);
    }

    private long insertHistory(Connection c, UUID taskId, String eventType, OffsetDateTime occurredAt,
                               String actorKind, UUID actorId, String reason, String detailJson,
                               UUID operationId, Long receivedResultId, Long inboundErrorId, UUID runId)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, actor_id, reason, "
                        + "operation_id, received_result_id, inbound_error_id, run_id, detail) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb) RETURNING id")) {
            ps.setObject(1, taskId);
            ps.setString(2, eventType);
            ps.setObject(3, occurredAt);
            ps.setString(4, actorKind);
            ps.setObject(5, actorId);
            ps.setString(6, reason);
            ps.setObject(7, operationId);
            if (receivedResultId == null) {
                ps.setObject(8, null);
            } else {
                ps.setLong(8, receivedResultId);
            }
            if (inboundErrorId == null) {
                ps.setObject(9, null);
            } else {
                ps.setLong(9, inboundErrorId);
            }
            ps.setObject(10, runId);
            ps.setString(11, detailJson);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private UUID insertDeliveryOperation(Connection c, UUID taskId, int attemptNo) throws SQLException {
        UUID operationId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, sent_at, "
                        + "request_payload, correlation_id) VALUES (?, ?, ?, 'SCHEDULER', ?, ?::jsonb, ?)")) {
            ps.setObject(1, operationId);
            ps.setObject(2, taskId);
            ps.setInt(3, attemptNo);
            ps.setObject(4, utcNow());
            ps.setString(5, "{\"businessTaskId\":\"" + taskId + "\"}");
            ps.setObject(6, UUID.randomUUID());
            ps.executeUpdate();
        }
        return operationId;
    }

    private long insertReceivedResult(Connection c, UUID taskId) throws SQLException {
        long externalSeq;
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(MAX(external_seq), 0) + 1 FROM received_results");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            externalSeq = rs.getLong(1);
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq, outcome, "
                        + "payload, occurred_at, received_at, source) "
                        + "VALUES (?, ?, 'EXECUTION', ?, 'SUCCESS', ?::jsonb, ?, ?, 'CALLBACK') RETURNING id")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, taskId);
            ps.setLong(3, externalSeq);
            ps.setString(4, "{\"report\":\"ok\"}");
            ps.setObject(5, utcNow());
            ps.setObject(6, utcNow());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private UUID insertReconciliationRun(Connection c) throws SQLException {
        UUID runId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reconciliation_runs (run_id, mode, started_at, status, cursor_before, cursor_after, "
                        + "fetched_count, inserted_count, duplicate_count, finding_count) "
                        + "VALUES (?, 'SCHEDULED', ?, 'RUNNING', 0, 0, 0, 0, 0, 0)")) {
            ps.setObject(1, runId);
            ps.setObject(2, utcNow());
            ps.executeUpdate();
        }
        return runId;
    }
}
