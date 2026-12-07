package com.secreate.backend.migration.exchange;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static com.secreate.backend.migration.exchange.ExchangeTestSupport.assertSqlState;

/**
 * Поведенческие проверки сверочного контура на реальном PostgreSQL 16: режимы и
 * состояния запусков, XOR "RUNNING без finished_at", оператор ровно для ручного
 * запуска (обязателен там и запрещён для расписания),
 * синглтон курсора, перечисление типов расхождений и единственный переход
 * OPEN -> RESOLVED с оператором и временем.
 */
class V2ReconciliationTest extends ExchangeMigrationTestBase {

    @Test
    void runModesAndStatusesAreRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);

            ExchangeTestSupport.insertRun(c, "SCHEDULED", null, "RUNNING", null);
            ExchangeTestSupport.insertRun(c, "MANUAL", operator, "COMPLETED",
                    ExchangeTestSupport.BASE_TIME.plusMinutes(1));

            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(c, "AUTO", null, "RUNNING", null));
            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(c, "SCHEDULED", null, "DONE", null));
        }
    }

    @Test
    void operatorIsPresentExactlyForManualRun() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);

            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(c, "MANUAL", null, "RUNNING", null));
            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(c, "SCHEDULED", operator, "RUNNING", null));

            ExchangeTestSupport.insertRun(c, "MANUAL", operator, "RUNNING", null);
            ExchangeTestSupport.insertRun(c, "SCHEDULED", null, "RUNNING", null);
        }
    }

    @Test
    void runningStatusXorFinishedAt() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);

            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(
                    c, "SCHEDULED", null, "RUNNING", ExchangeTestSupport.BASE_TIME));
            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(
                    c, "MANUAL", operator, "COMPLETED", null));
            assertSqlState("23514", () -> ExchangeTestSupport.insertRun(
                    c, "SCHEDULED", null, "FAILED", null));

            ExchangeTestSupport.insertRun(c, "SCHEDULED", null, "FAILED",
                    ExchangeTestSupport.BASE_TIME.plusMinutes(2));
        }
    }

    @Test
    void runCountersAreMandatory() throws Exception {
        try (Connection c = openConnection()) {
            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO reconciliation_runs (run_id, mode, started_at, status, cursor_before, "
                                + "cursor_after, fetched_count, inserted_count, duplicate_count, finding_count) "
                                + "VALUES (?, 'SCHEDULED', ?, 'RUNNING', 0, 0, NULL, 0, 0, 0)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, ExchangeTestSupport.BASE_TIME);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void cursorIsSingleton() throws Exception {
        try (Connection c = openConnection()) {
            insertCursor(c, 1, 42);

            assertSqlState("23514", () -> insertCursor(c, 2, 100));
            assertSqlState("23505", () -> insertCursor(c, 1, 100));
        }
    }

    @Test
    void findingsAreResolvableOnceWithOperatorAndTime() throws Exception {
        try (Connection c = openConnection()) {
            UUID operator = ExchangeTestSupport.insertUser(c);
            UUID runId = ExchangeTestSupport.insertRun(c, "SCHEDULED", null, "RUNNING", null);

            insertFinding(c, runId, "MISSING_INBOUND_RESULT", "OPEN", null, null);
            insertFinding(c, runId, "OUTCOME_MISMATCH", "RESOLVED", operator, ExchangeTestSupport.BASE_TIME);
            insertFinding(c, runId, "EXECUTION_COUNT_MISMATCH", "OPEN", null, null);

            assertSqlState("23514", () -> insertFinding(c, runId, "UNKNOWN_TYPE", "OPEN", null, null));
            assertSqlState("23514", () -> insertFinding(c, runId, "OUTCOME_MISMATCH", "CLOSED", null, null));
            assertSqlState("23514", () -> insertFinding(c, runId, "OUTCOME_MISMATCH", "RESOLVED", null, null));
            assertSqlState("23514",
                    () -> insertFinding(c, runId, "OUTCOME_MISMATCH", "RESOLVED", null, ExchangeTestSupport.BASE_TIME));
            assertSqlState("23514",
                    () -> insertFinding(c, runId, "OUTCOME_MISMATCH", "RESOLVED", operator, null));
            assertSqlState("23503", () -> insertFinding(c, UUID.randomUUID(), "OUTCOME_MISMATCH", "OPEN", null, null));
            assertSqlState("23503", () -> insertFinding(
                    c, runId, "OUTCOME_MISMATCH", "RESOLVED", UUID.randomUUID(), ExchangeTestSupport.BASE_TIME));
        }
    }

    private static void insertCursor(Connection c, int id, long lastExternalSeq) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reconciliation_cursor (id, last_external_seq, updated_at) VALUES (?, ?, ?)")) {
            ps.setInt(1, id);
            ps.setLong(2, lastExternalSeq);
            ps.setObject(3, ExchangeTestSupport.BASE_TIME);
            ps.executeUpdate();
        }
    }

    private static void insertFinding(Connection c, UUID runId, String type, String status,
                                      UUID resolvedBy, java.time.OffsetDateTime resolvedAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO reconciliation_findings (run_id, type, detail, status, resolved_by, resolved_at) "
                        + "VALUES (?, ?, 'detail', ?, ?, ?)")) {
            ps.setObject(1, runId);
            ps.setString(2, type);
            ps.setString(3, status);
            ps.setObject(4, resolvedBy);
            ps.setObject(5, resolvedAt);
            ps.executeUpdate();
        }
    }
}
