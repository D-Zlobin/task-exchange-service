package com.secreate.backend.integration.reconciliation;

import com.secreate.backend.integration.results.InboundErrorRecorder;
import com.secreate.backend.integration.results.ReceivedResultRepository;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.integration.results.ResultsPostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Общее окружение проверок сверки WP-03-09: разделяемый PostgreSQL 16
 * (наследуется от базы WP-03-07 со всей цепочкой миграций), сборка прогона
 * на реальных JdbcTemplate/TransactionManager и реальном HTTP-клиенте к
 * подменному эмулятору. Курсорный синглтон очищается перед каждым тестом,
 * чтобы сценарии не зависели от порядка классов в общей JVM.
 */
public abstract class ReconciliationPostgresTestBase extends ResultsPostgresTestBase {

    protected static final String SERVICE_TOKEN = "test-reconciliation-service-token";

    @BeforeEach
    void resetReconciliationCursor() {
        jdbcTemplate(dataSource()).update("DELETE FROM reconciliation_cursor");
    }

    protected static ResultProcessingService processingService(DataSource dataSource) {
        return service(dataSource);
    }

    protected static ReconciliationRunner runner(DataSource dataSource, String emulatorBaseUrl) {
        return runner(dataSource, new ReconciliationProperties(
                emulatorBaseUrl, SERVICE_TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(5),
                100, 100, Duration.ofSeconds(10)));
    }

    protected static ReconciliationRunner runner(DataSource dataSource, ReconciliationProperties properties) {
        JdbcTemplate jdbc = jdbcTemplate(dataSource);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        return new ReconciliationRunner(
                transactionManager,
                new ReconciliationRepository(jdbc),
                new EmulatorReconciliationClient(properties.emulatorBaseUrl(), properties.serviceToken(),
                        properties.connectTimeout(), properties.readTimeout()),
                processingService(dataSource),
                Clock.systemUTC(),
                properties);
    }

    protected static ReconciliationRepository reconciliationRepository(DataSource dataSource) {
        return new ReconciliationRepository(jdbcTemplate(dataSource));
    }

    protected static UUID insertOperator(JdbcTemplate jdbc, String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'OPERATOR', ?, true, ?)",
                id, login, "Тестовый оператор " + login,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    /** Ручное закрытие задания напрямую в БД (состояние после WP-03-10). */
    protected static void insertManualClosure(JdbcTemplate jdbc, UUID businessTaskId, UUID operatorId) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, 'Закрыто для проверки поздних результатов',"
                        + " 'закрыто для проверки поздних результатов', ?, ?)",
                businessTaskId, operatorId, Timestamp.from(now.toInstant()));
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'MANUALLY_CLOSED', next_attempt_at = NULL,"
                + " updated_at = ? WHERE business_task_id = ?", Timestamp.from(now.toInstant()), businessTaskId);
    }

    protected record RunRow(UUID runId, String mode, UUID operatorId, String status,
                            long cursorBefore, long cursorAfter, Long newCursor,
                            int fetchedCount, int insertedCount, int duplicateCount, int findingCount,
                            String errorMessage, OffsetDateTime finishedAt) {
    }

    protected static List<RunRow> runs(JdbcTemplate jdbc) {
        return jdbc.query("SELECT run_id, mode, operator_id, status, cursor_before, cursor_after, new_cursor,"
                        + " fetched_count, inserted_count, duplicate_count, finding_count, error_message,"
                        + " finished_at FROM reconciliation_runs ORDER BY started_at, run_id",
                (rs, rowNum) -> new RunRow(
                        rs.getObject("run_id", UUID.class),
                        rs.getString("mode"),
                        rs.getObject("operator_id", UUID.class),
                        rs.getString("status"),
                        rs.getLong("cursor_before"),
                        rs.getLong("cursor_after"),
                        (Long) rs.getObject("new_cursor"),
                        rs.getInt("fetched_count"),
                        rs.getInt("inserted_count"),
                        rs.getInt("duplicate_count"),
                        rs.getInt("finding_count"),
                        rs.getString("error_message"),
                        rs.getObject("finished_at", OffsetDateTime.class)));
    }

    /** Запуск по идентификатору: разделяемый контейнер хранит запуски других тестов. */
    protected static RunRow runById(JdbcTemplate jdbc, UUID runId) {
        return runs(jdbc).stream()
                .filter(run -> run.runId().equals(runId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Запуск сверки не найден: " + runId));
    }

    protected record FindingRow(String type, UUID businessTaskId, UUID resultId, Long externalSeq,
                                String detail, String status, UUID resolvedBy) {
    }

    protected static List<FindingRow> findings(JdbcTemplate jdbc, UUID runId) {
        return jdbc.query("SELECT type, business_task_id, result_id, external_seq, detail, status, resolved_by"
                        + " FROM reconciliation_findings WHERE run_id = ? ORDER BY id",
                (rs, rowNum) -> new FindingRow(
                        rs.getString("type"),
                        rs.getObject("business_task_id", UUID.class),
                        rs.getObject("result_id", UUID.class),
                        (Long) rs.getObject("external_seq"),
                        rs.getString("detail"),
                        rs.getString("status"),
                        rs.getObject("resolved_by", UUID.class)),
                runId);
    }

    protected record ReceiptRow(long id, UUID resultId, String source, UUID reconciliationRunId,
                                long receiveSequence, OffsetDateTime occurredAt) {
    }

    protected static List<ReceiptRow> receipts(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT id, result_id, source, reconciliation_run_id, receive_sequence, occurred_at"
                        + " FROM received_results WHERE business_task_id = ? ORDER BY receive_sequence",
                (rs, rowNum) -> new ReceiptRow(
                        rs.getLong("id"),
                        rs.getObject("result_id", UUID.class),
                        rs.getString("source"),
                        rs.getObject("reconciliation_run_id", UUID.class),
                        rs.getLong("receive_sequence"),
                        rs.getObject("occurred_at", OffsetDateTime.class)),
                businessTaskId);
    }

    protected static Long latestResultId(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? (Long) rs.getObject(1) : null, businessTaskId);
    }

    protected static String queueState(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?", String.class, businessTaskId);
    }

    protected static Long cursorValue(JdbcTemplate jdbc) {
        List<Long> values = jdbc.query("SELECT last_external_seq FROM reconciliation_cursor WHERE id = 1",
                (rs, rowNum) -> rs.getLong(1));
        return values.isEmpty() ? null : values.get(0);
    }

    protected record HistoryRow(String eventType, UUID runId, String detail) {
    }

    protected static List<HistoryRow> history(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT event_type, run_id, detail::text AS detail FROM task_history"
                        + " WHERE business_task_id = ? ORDER BY id",
                (rs, rowNum) -> new HistoryRow(
                        rs.getString("event_type"),
                        rs.getObject("run_id", UUID.class),
                        rs.getString("detail")),
                businessTaskId);
    }
}
