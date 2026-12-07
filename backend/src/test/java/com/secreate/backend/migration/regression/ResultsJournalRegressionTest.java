package com.secreate.backend.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Журнальные свойства обмена основной БД: операции доставки только добавляются,
 * дубли result_id и поздние occurred_at сохраняются отдельными записями,
 * монотонный порядок получения назначает БД, прежние записи не переписываются.
 */
class ResultsJournalRegressionTest extends RegressionTestBase {

    @Test
    void eachPhysicalSendAppendsOperationWithNewOperationId() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "journal-ops", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Журнал отправок");

        insertDeliveryOperation(connection, taskId, 1);
        insertDeliveryOperation(connection, taskId, 2);
        assertThat(countRows(connection, "delivery_operations")).isEqualTo(2);

        // Тот же номер попытки для того же задания запрещён журнальным уникальным ключом.
        expectSqlState(SQLSTATE_UNIQUE_VIOLATION, () -> insertDeliveryOperation(connection, taskId, 2));
    }

    @Test
    void duplicateResultIdIsStoredAsSeparateRowWithNextReceiveSequence() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "dup-result", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Дубль результата");
        UUID resultId = UUID.randomUUID();

        long firstRow = insertReceivedResult(taskId, resultId, 1);
        long secondRow = insertReceivedResult(taskId, resultId, 1);
        long thirdRow = insertReceivedResult(taskId, resultId, 1);

        assertThat(countRows(connection, "received_results")).isEqualTo(3);
        assertThat(secondRow).isGreaterThan(firstRow);
        assertThat(thirdRow).isGreaterThan(secondRow);
        assertThat(receiveSequenceOf(firstRow))
                .isLessThan(receiveSequenceOf(secondRow))
                .isLessThan(receiveSequenceOf(thirdRow));
    }

    @Test
    void lateOccurredAtKeepsEarlierRowsAndAppendsSeparateRecord() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "late-result", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Поздний результат");
        // Миллисекундная точность: PostgreSQL хранит микросекунды, nanos обрезаем.
        OffsetDateTime now = utcNow().truncatedTo(ChronoUnit.MILLIS);
        OffsetDateTime earlierOccurred = now.minusDays(3);

        long firstRow = insertReceivedResultAt(taskId, UUID.randomUUID(), now, now.minusHours(1));
        long lateRow = insertReceivedResultAt(taskId, UUID.randomUUID(), now, earlierOccurred);

        assertThat(countRows(connection, "received_results")).isEqualTo(2);
        assertThat(lateRow).isGreaterThan(firstRow);
        assertThat(occurredAtOf(firstRow)).isEqualTo(now.minusHours(1));
        assertThat(occurredAtOf(lateRow)).isEqualTo(earlierOccurred);
    }

    @Test
    void latestResultPointerMovesToNewestRowWithoutTouchingHistory() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "pointer-move", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Указатель актуальности");
        UUID resultId = UUID.randomUUID();

        long firstRow = insertReceivedResult(taskId, resultId, 7);
        setLatestReceivedResult(taskId, firstRow);
        long secondRow = insertReceivedResult(taskId, resultId, 7);
        setLatestReceivedResult(taskId, secondRow);

        assertThat(countRows(connection, "received_results")).isEqualTo(2);
        assertThat(latestReceivedResultOf(taskId)).isEqualTo(secondRow);
        assertThat(receiveSequenceOf(firstRow)).isLessThan(receiveSequenceOf(secondRow));

        // Удаление истории не требуется и FK указателя её не ломает: строки целы.
        assertThat(occurredAtOf(firstRow)).isNotNull();
    }

    @Test
    void queueAttemptCounterIsNotCappedBySchema() throws Exception {
        migrateFullChain();
        UUID initiator = insertUser(connection, "queue-attempts", "OPERATOR");
        UUID taskId = insertTask(connection, initiator, "Счётчик попыток");
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_queue (business_task_id, exchange_state, attempt_count, updated_at) "
                        + "VALUES (?, 'PENDING_RETRY', 0, ?)")) {
            ps.setObject(1, taskId);
            ps.setObject(2, utcNow());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE delivery_queue SET attempt_count = 1000000, next_attempt_at = ? WHERE business_task_id = ?")) {
            ps.setObject(1, utcNow().minusMinutes(1));
            ps.setObject(2, taskId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    // --- helpers ---

    private long insertReceivedResult(UUID taskId, UUID resultId, long externalSeq) throws Exception {
        OffsetDateTime now = utcNow();
        return insertReceivedResultAt(taskId, resultId, now, now, externalSeq);
    }

    private long insertReceivedResultAt(UUID taskId, UUID resultId, OffsetDateTime receivedAt,
                                        OffsetDateTime occurredAt) throws Exception {
        return insertReceivedResultAt(taskId, resultId, receivedAt, occurredAt, 1);
    }

    private long insertReceivedResultAt(UUID taskId, UUID resultId, OffsetDateTime receivedAt,
                                        OffsetDateTime occurredAt, long externalSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO received_results (result_id, business_task_id, result_origin, external_seq, outcome, "
                        + "payload, occurred_at, received_at, source) "
                        + "VALUES (?, ?, 'EXECUTION', ?, 'SUCCESS', '{}'::jsonb, ?, ?, 'CALLBACK') RETURNING id")) {
            ps.setObject(1, resultId);
            ps.setObject(2, taskId);
            ps.setLong(3, externalSeq);
            ps.setObject(4, occurredAt);
            ps.setObject(5, receivedAt);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private long receiveSequenceOf(long rowId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT receive_sequence FROM received_results WHERE id = ?")) {
            ps.setLong(1, rowId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private OffsetDateTime occurredAtOf(long rowId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT occurred_at FROM received_results WHERE id = ?")) {
            ps.setLong(1, rowId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, OffsetDateTime.class);
            }
        }
    }

    private void setLatestReceivedResult(UUID taskId, long resultRowId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?")) {
            ps.setLong(1, resultRowId);
            ps.setObject(2, taskId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private Long latestReceivedResultOf(UUID taskId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?")) {
            ps.setObject(1, taskId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, Long.class);
            }
        }
    }
}
