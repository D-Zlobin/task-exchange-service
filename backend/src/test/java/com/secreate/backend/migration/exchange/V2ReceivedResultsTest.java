package com.secreate.backend.migration.exchange;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.secreate.backend.migration.exchange.ExchangeTestSupport.assertSqlState;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Поведенческие проверки received_results и указателя tasks.latest_received_result_id
 * на реальном PostgreSQL 16: дубли result_id и поздние/ранние occurred_at сохраняются
 * отдельными записями, receive_sequence монотонен и уникален, исходы связаны с
 * payload/error_message, каналы CALLBACK/RECONCILIATION связаны с запуском сверки,
 * CORRECTED не привязан к операции, актуальный указатель ссылается на запись получения.
 */
class V2ReceivedResultsTest extends ExchangeMigrationTestBase {

    @Test
    void duplicateResultIdsAreStoredAsSeparateReceipts() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID resultId = UUID.randomUUID();

            ExchangeTestSupport.insertReceivedResult(c, taskId, resultId);
            ExchangeTestSupport.insertReceivedResult(c, taskId, resultId);

            assertThat(ExchangeTestSupport.countResultsByResultId(c, resultId)).isEqualTo(2);
        }
    }

    @Test
    void resultArrivingLaterWithEarlierOccurredAtBecomesActualWithoutRewritingHistory() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID resultId = UUID.randomUUID();
            OffsetDateTime laterOccurred = OffsetDateTime.of(2026, 2, 1, 12, 0, 0, 0, ZoneOffset.UTC);
            OffsetDateTime earlierOccurred = laterOccurred.minusDays(3);

            long firstReceipt = ExchangeTestSupport.insertReceivedResult(
                    c, taskId, resultId, "CALLBACK", "EXECUTION", "SUCCESS", 1, laterOccurred, laterOccurred, null, null);
            long lateReceiptWithEarlierOccurred = ExchangeTestSupport.insertReceivedResult(
                    c, taskId, resultId, "CALLBACK", "EXECUTION", "FAILURE", 1, earlierOccurred,
                    laterOccurred.plusMinutes(5), null, null);

            assertThat(ExchangeTestSupport.countResultsByResultId(c, resultId)).isEqualTo(2);
            assertThat(ExchangeTestSupport.receiveSequenceOf(c, lateReceiptWithEarlierOccurred))
                    .isGreaterThan(ExchangeTestSupport.receiveSequenceOf(c, firstReceipt));

            ExchangeTestSupport.setLatestReceivedResult(c, taskId, lateReceiptWithEarlierOccurred);
            assertThat(latestReceivedResultOf(c, taskId)).isEqualTo(lateReceiptWithEarlierOccurred);
        }
    }

    @Test
    void receiveSequenceIsMonotonicAcrossReceipts() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            List<Long> sequences = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                long id = ExchangeTestSupport.insertReceivedResult(c, taskId, UUID.randomUUID());
                sequences.add(ExchangeTestSupport.receiveSequenceOf(c, id));
            }

            assertThat(sequences).isSorted().doesNotHaveDuplicates();
        }
    }

    @Test
    void receiveSequenceIsUnique() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            long explicitSequence = 9_000_000;
            insertWithExplicitReceiveSequence(c, taskId, explicitSequence);

            assertSqlState("23505", () -> insertWithExplicitReceiveSequence(c, taskId, explicitSequence));
        }
    }

    @Test
    void outcomeDeterminesPayloadOrErrorMessage() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID resultId = UUID.randomUUID();

            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "SUCCESS", null, null));
            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "SUCCESS", "{\"ok\":true}", "error"));
            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "FAILURE", null, null));
            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "FAILURE", "{\"ok\":true}", "error"));
            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "FAILURE", null, ""));
            assertSqlState("23514", () -> insertRawResult(c, taskId, resultId, "FAILURE", null, "e".repeat(4001)));

            insertRawResult(c, taskId, resultId, "FAILURE", null, "e".repeat(4000));
        }
    }

    @Test
    void outcomeAndOriginAndSourceAreRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID resultId = UUID.randomUUID();

            assertSqlState("23514", () -> insertFullResult(c, taskId, resultId, "EXECUTION", "DONE", "CALLBACK", null));
            assertSqlState("23514", () -> insertFullResult(c, taskId, resultId, "FIRST", "SUCCESS", "CALLBACK", null));
            assertSqlState("23514", () -> insertFullResult(c, taskId, resultId, "EXECUTION", "SUCCESS", "POLL", null));
        }
    }

    @Test
    void correctedResultIsNotBoundToDeliveryOperation() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID operationId = ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "SCHEDULER", null);

            assertSqlState("23514", () -> ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "CALLBACK", "CORRECTED", "SUCCESS",
                    1, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, operationId, null));

            ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "CALLBACK", "CORRECTED", "SUCCESS",
                    2, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, null, null);
        }
    }

    @Test
    void reconciliationSourceRequiresRunAndCallbackHasNone() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);
            UUID runId = ExchangeTestSupport.insertRun(c, "MANUAL", initiator, "RUNNING", null);

            assertSqlState("23514", () -> ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "RECONCILIATION", "EXECUTION", "SUCCESS",
                    1, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, null, null));
            assertSqlState("23514", () -> ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "CALLBACK", "EXECUTION", "SUCCESS",
                    2, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, null, runId));
            assertSqlState("23503", () -> ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "RECONCILIATION", "EXECUTION", "SUCCESS",
                    3, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, null, UUID.randomUUID()));

            ExchangeTestSupport.insertReceivedResult(
                    c, taskId, UUID.randomUUID(), "RECONCILIATION", "EXECUTION", "SUCCESS",
                    4, ExchangeTestSupport.BASE_TIME, ExchangeTestSupport.BASE_TIME, null, runId);
        }
    }

    @Test
    void latestReceivedResultPointerReferencesExistingReceiptOnly() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            ExchangeTestSupport.setLatestReceivedResult(c, taskId, null);

            long receiptId = ExchangeTestSupport.insertReceivedResult(c, taskId, UUID.randomUUID());
            ExchangeTestSupport.setLatestReceivedResult(c, taskId, receiptId);
            assertThat(latestReceivedResultOf(c, taskId)).isEqualTo(receiptId);

            assertSqlState("23503", () -> ExchangeTestSupport.setLatestReceivedResult(c, taskId, receiptId + 1_000_000));
        }
    }

    private static Long latestReceivedResultOf(Connection c, UUID taskId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?")) {
            ps.setObject(1, taskId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return (Long) rs.getObject(1);
            }
        }
    }

    private static void insertWithExplicitReceiveSequence(Connection c, UUID taskId, long receiveSequence)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq, outcome, "
                        + "payload, occurred_at, received_at, receive_sequence, source) "
                        + "VALUES (?, ?, 'EXECUTION', 1, 'SUCCESS', '{}'::jsonb, ?, ?, ?, 'CALLBACK')")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, taskId);
            ps.setObject(3, ExchangeTestSupport.BASE_TIME);
            ps.setObject(4, ExchangeTestSupport.BASE_TIME);
            ps.setLong(5, receiveSequence);
            ps.executeUpdate();
        }
    }

    private static void insertRawResult(Connection c, UUID taskId, UUID resultId, String outcome,
                                        String payload, String errorMessage) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq, outcome, "
                        + "payload, error_message, occurred_at, received_at, source) "
                        + "VALUES (?, ?, 'EXECUTION', 1, ?, ?::jsonb, ?, ?, ?, 'CALLBACK')")) {
            ps.setObject(1, resultId);
            ps.setObject(2, taskId);
            ps.setString(3, outcome);
            ps.setString(4, payload);
            ps.setString(5, errorMessage);
            ps.setObject(6, ExchangeTestSupport.BASE_TIME);
            ps.setObject(7, ExchangeTestSupport.BASE_TIME);
            ps.executeUpdate();
        }
    }

    private static void insertFullResult(Connection c, UUID taskId, UUID resultId, String origin, String outcome,
                                         String source, UUID runId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq, outcome, "
                        + "payload, occurred_at, received_at, source, reconciliation_run_id) "
                        + "VALUES (?, ?, ?, 1, ?, '{}'::jsonb, ?, ?, ?, ?)")) {
            ps.setObject(1, resultId);
            ps.setObject(2, taskId);
            ps.setString(3, origin);
            ps.setString(4, outcome);
            ps.setObject(5, ExchangeTestSupport.BASE_TIME);
            ps.setObject(6, ExchangeTestSupport.BASE_TIME);
            ps.setString(7, source);
            ps.setObject(8, runId);
            ps.executeUpdate();
        }
    }
}
