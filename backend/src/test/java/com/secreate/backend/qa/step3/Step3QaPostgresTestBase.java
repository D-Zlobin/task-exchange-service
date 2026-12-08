package com.secreate.backend.qa.step3;

import com.secreate.backend.integration.delivery.DeliveryBackoffPolicy;
import com.secreate.backend.integration.delivery.DeliveryProcessor;
import com.secreate.backend.integration.delivery.DeliveryQueueRepository;
import com.secreate.backend.integration.delivery.EmulatorDeliveryClient;
import com.secreate.backend.integration.reconciliation.EmulatorReconciliationClient;
import com.secreate.backend.integration.reconciliation.ReconciliationProperties;
import com.secreate.backend.integration.reconciliation.ReconciliationRepository;
import com.secreate.backend.integration.reconciliation.ReconciliationRunner;
import com.secreate.backend.integration.results.InboundErrorRecorder;
import com.secreate.backend.integration.results.ReceivedResultRepository;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.operator.actions.OperatorTaskActionRepository;
import com.secreate.backend.operator.actions.OperatorTaskActionService;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.command.persistence.TaskCommandRepository;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Независимое окружение QA-набора WP-03-13 (серверные части П10 и П14):
 * один разделяемый PostgreSQL 16 на Testcontainers с полной цепочкой
 * Flyway-миграций основной БД. Production-сервисы (создание заданий, ручные
 * retry/close, обработчик результатов, сверка, доставка) собираются на
 * реальных JdbcTemplate/TransactionManager без контекста приложения и без
 * mock-замен; HTTP-вызовы идут к локальным подменным серверам эмулятора.
 * Изоляция между тестами — TRUNCATE разделяемой БД, ручная очистка не нужна.
 */
public abstract class Step3QaPostgresTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return container;
    }

    protected static DataSource dataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    protected static JdbcTemplate jdbc(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    // ---------------------------------------------------------------------
    // Сборка production-сервисов
    // ---------------------------------------------------------------------

    protected static DeliveryProcessor deliveryProcessor(DataSource dataSource, String emulatorBaseUrl,
                                                         Clock clock, int batchSize) {
        JdbcTemplate jdbc = jdbc(dataSource);
        EmulatorDeliveryClient client = new EmulatorDeliveryClient(
                emulatorBaseUrl, "qa-service-token", Duration.ofSeconds(2), Duration.ofSeconds(2));
        DeliveryBackoffPolicy backoff = new DeliveryBackoffPolicy(
                Duration.ofSeconds(5), Duration.ofMinutes(5), 0.0, new Random(1));
        return new DeliveryProcessor(new DataSourceTransactionManager(dataSource),
                new DeliveryQueueRepository(jdbc), client, backoff, clock, batchSize);
    }

    /** Сервис ручных действий с реальной доставкой (без mock DeliveryProcessor). */
    protected static OperatorTaskActionService actionService(DataSource dataSource, Clock clock,
                                                             String emulatorBaseUrl) {
        return new OperatorTaskActionService(
                new DataSourceTransactionManager(dataSource),
                new OperatorTaskActionRepository(jdbc(dataSource)),
                deliveryProcessor(dataSource, emulatorBaseUrl, clock, 25),
                clock);
    }

    protected static ResultProcessingService resultService(DataSource dataSource, Clock clock) {
        JdbcTemplate jdbc = jdbc(dataSource);
        return new ResultProcessingService(
                new DataSourceTransactionManager(dataSource),
                new ReceivedResultRepository(jdbc),
                new InboundErrorRecorder(jdbc),
                clock);
    }

    protected static ReconciliationRunner reconciliationRunner(DataSource dataSource, String emulatorBaseUrl,
                                                               Clock clock) {
        ReconciliationProperties properties = new ReconciliationProperties(
                emulatorBaseUrl, "qa-service-token", Duration.ofSeconds(2), Duration.ofSeconds(5),
                100, 100, Duration.ofSeconds(10));
        JdbcTemplate jdbc = jdbc(dataSource);
        return new ReconciliationRunner(
                new DataSourceTransactionManager(dataSource),
                new ReconciliationRepository(jdbc),
                new EmulatorReconciliationClient(properties.emulatorBaseUrl(), properties.serviceToken(),
                        properties.connectTimeout(), properties.readTimeout()),
                resultService(dataSource, clock),
                clock,
                properties);
    }

    protected static TaskCommandService taskCommandService(DataSource dataSource) {
        JdbcTemplate jdbc = jdbc(dataSource);
        return new TaskCommandService(new DataSourceTransactionManager(dataSource),
                new TaskCommandRepository(jdbc), new TaskDetailsAssembler(jdbc));
    }

    // ---------------------------------------------------------------------
    // Фикстуры
    // ---------------------------------------------------------------------

    protected static UUID insertUser(JdbcTemplate jdbc, String login, String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', ?, ?, true, ?)",
                id, login, role, "Тест " + role + " " + login, Timestamp.from(Instant.now()));
        return id;
    }

    /**
     * Момент создания фикстурных заданий: фиксированная константа раньше всех
     * тестовых часов набора, чтобы accepted_at (из управляемых часов сервисов)
     * никогда не оказывался раньше created_at независимо от реального времени
     * запуска (tasks_accepted_after_created_check).
     */
    private static final OffsetDateTime FIXTURE_CREATED_AT = OffsetDateTime.parse("2026-12-08T00:00:00Z");

    /** Атомарная пара tasks + delivery_queue, как при создании задания API. */
    protected static UUID insertTaskWithQueue(JdbcTemplate jdbc, UUID initiatorId, String exchangeState,
                                              int attemptCount, OffsetDateTime nextAttemptAt) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime createdAt = FIXTURE_CREATED_AT;
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, ?, 'Описание проверочного задания', ?)",
                businessTaskId, initiatorId, "Задание " + businessTaskId, Timestamp.from(createdAt.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at, "
                        + "attempt_count, updated_at) VALUES (?, ?, ?, ?, ?)",
                businessTaskId, exchangeState,
                nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt.toInstant()),
                attemptCount, Timestamp.from(createdAt.toInstant()));
        return businessTaskId;
    }

    protected static String successMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                           long sequence, OffsetDateTime occurredAt) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"sum\":42},"
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    protected static String failureMessage(UUID resultId, UUID businessTaskId, UUID operationId,
                                           long sequence, OffsetDateTime occurredAt, String errorMessage) {
        return "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"FAILURE\",\"errorMessage\":\"" + errorMessage + "\","
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":" + sequence + "}";
    }

    // ---------------------------------------------------------------------
    // Чтение состояния
    // ---------------------------------------------------------------------

    protected record QueueRow(String exchangeState, int attemptCount, OffsetDateTime nextAttemptAt,
                              String pendingTrigger, UUID pendingOperatorId) {
    }

    protected static QueueRow queueRow(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT exchange_state, attempt_count, next_attempt_at, pending_trigger, pending_operator_id "
                        + "FROM delivery_queue WHERE business_task_id = ?",
                (rs, rowNum) -> new QueueRow(rs.getString("exchange_state"), rs.getInt("attempt_count"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class),
                        rs.getString("pending_trigger"),
                        rs.getObject("pending_operator_id", UUID.class)),
                businessTaskId);
    }

    protected record OperationRow(UUID operationId, UUID correlationId, int attemptNo, String trigger,
                                  UUID operatorId, String responseStatus) {
    }

    protected static List<OperationRow> operations(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT operation_id, correlation_id, attempt_no, trigger, operator_id, "
                        + "response_status FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                (rs, rowNum) -> new OperationRow(
                        rs.getObject("operation_id", UUID.class),
                        rs.getObject("correlation_id", UUID.class),
                        rs.getInt("attempt_no"),
                        rs.getString("trigger"),
                        rs.getObject("operator_id", UUID.class),
                        rs.getString("response_status")),
                businessTaskId);
    }

    protected record HistoryRow(long id, String eventType, String actorKind, UUID actorId, String reason) {
    }

    protected static List<HistoryRow> history(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT id, event_type, actor_kind, actor_id, reason FROM task_history "
                        + "WHERE business_task_id = ? ORDER BY id",
                (rs, rowNum) -> new HistoryRow(rs.getLong("id"), rs.getString("event_type"),
                        rs.getString("actor_kind"), rs.getObject("actor_id", UUID.class),
                        rs.getString("reason")),
                businessTaskId);
    }

    protected static List<String> historyEventTypes(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    protected record ReceiptRow(long id, UUID resultId, String outcome, long receiveSequence, String source,
                                UUID reconciliationRunId, OffsetDateTime occurredAt) {
    }

    protected static List<ReceiptRow> receipts(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT id, result_id, outcome, receive_sequence, source, reconciliation_run_id, "
                        + "occurred_at FROM received_results WHERE business_task_id = ? ORDER BY receive_sequence",
                (rs, rowNum) -> new ReceiptRow(rs.getLong("id"), rs.getObject("result_id", UUID.class),
                        rs.getString("outcome"), rs.getLong("receive_sequence"), rs.getString("source"),
                        rs.getObject("reconciliation_run_id", UUID.class),
                        rs.getObject("occurred_at", OffsetDateTime.class)),
                businessTaskId);
    }

    protected static Long latestResultPointer(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT latest_received_result_id FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? (Long) rs.getObject(1) : null, businessTaskId);
    }

    protected static OffsetDateTime acceptedAt(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT accepted_at FROM tasks WHERE business_task_id = ?",
                rs -> rs.next() ? rs.getObject("accepted_at", OffsetDateTime.class) : null, businessTaskId);
    }

    protected record ClosureRow(String reason, String reasonNorm, UUID closedBy, OffsetDateTime closedAt) {
    }

    protected static ClosureRow closureRow(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT reason, reason_norm, closed_by, closed_at FROM manual_closures "
                        + "WHERE business_task_id = ?",
                rs -> rs.next()
                        ? new ClosureRow(rs.getString("reason"), rs.getString("reason_norm"),
                        rs.getObject("closed_by", UUID.class), rs.getObject("closed_at", OffsetDateTime.class))
                        : null,
                businessTaskId);
    }

    protected record ActionKeyRow(String action, String idempotencyKey, String requestHash) {
    }

    protected static List<ActionKeyRow> actionKeys(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT action, idempotency_key, request_hash FROM action_keys "
                        + "WHERE subject_task_id = ? ORDER BY id",
                (rs, rowNum) -> new ActionKeyRow(rs.getString("action"), rs.getString("idempotency_key"),
                        rs.getString("request_hash")),
                businessTaskId);
    }

    protected record RunRow(UUID runId, String mode, String status, long cursorBefore, long cursorAfter,
                            Long newCursor, int fetchedCount, int insertedCount, int duplicateCount,
                            int findingCount) {
    }

    protected static List<RunRow> runs(JdbcTemplate jdbc) {
        return jdbc.query("SELECT run_id, mode, status, cursor_before, cursor_after, new_cursor, "
                        + "fetched_count, inserted_count, duplicate_count, finding_count "
                        + "FROM reconciliation_runs ORDER BY started_at, run_id",
                (rs, rowNum) -> new RunRow(rs.getObject("run_id", UUID.class), rs.getString("mode"),
                        rs.getString("status"), rs.getLong("cursor_before"), rs.getLong("cursor_after"),
                        (Long) rs.getObject("new_cursor"), rs.getInt("fetched_count"),
                        rs.getInt("inserted_count"), rs.getInt("duplicate_count"), rs.getInt("finding_count")));
    }

    protected static RunRow runById(JdbcTemplate jdbc, UUID runId) {
        return runs(jdbc).stream()
                .filter(run -> run.runId().equals(runId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Запуск сверки не найден: " + runId));
    }

    protected static int findingsCount(JdbcTemplate jdbc, UUID runId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM reconciliation_findings WHERE run_id = ?", Integer.class, runId);
    }

    protected static Long cursorValue(JdbcTemplate jdbc) {
        List<Long> values = jdbc.query("SELECT last_external_seq FROM reconciliation_cursor WHERE id = 1",
                (rs, rowNum) -> rs.getLong(1));
        return values.isEmpty() ? null : values.get(0);
    }

    protected static long countRows(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    // ---------------------------------------------------------------------
    // Глобальные инварианты сериализуемого состояния (П14.7)
    // ---------------------------------------------------------------------

    /**
     * Проверки, которые обязаны выполняться при любом чередовании гонок:
     * отсутствие lost update указателя актуального результата, дублей
     * заданий/событий, отправок после подтверждённого закрытия и невозможных
     * состояний очереди. Все запросы идут по всей (очищенной перед тестом) БД.
     */
    protected static void assertGlobalInvariants(JdbcTemplate jdbc) {
        assertThat(jdbc.queryForList(
                "SELECT t.business_task_id::text FROM tasks t "
                        + "JOIN received_results actual ON actual.id = t.latest_received_result_id "
                        + "WHERE actual.business_task_id <> t.business_task_id "
                        + "OR actual.receive_sequence <> (SELECT max(rr.receive_sequence) FROM received_results rr "
                        + "WHERE rr.business_task_id = t.business_task_id)", String.class))
                .as("указатель актуального результата указывает на последнее получение своего задания")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT t.business_task_id::text FROM tasks t WHERE t.latest_received_result_id IS NULL "
                        + "AND EXISTS (SELECT 1 FROM received_results rr "
                        + "WHERE rr.business_task_id = t.business_task_id)", String.class))
                .as("задание с полученными результатами имеет указатель актуального результата")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT business_task_id::text FROM delivery_operations GROUP BY business_task_id "
                        + "HAVING min(attempt_no) <> 1 OR max(attempt_no) <> count(*)", String.class))
                .as("attempt_no операций каждого задания образуют плотную последовательность 1..n без дублей")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT q.business_task_id::text FROM delivery_queue q "
                        + "LEFT JOIN delivery_operations o ON o.business_task_id = q.business_task_id "
                        + "GROUP BY q.business_task_id, q.attempt_count "
                        + "HAVING q.attempt_count <> count(o.operation_id)", String.class))
                .as("счётчик попыток очереди равен числу журнальных операций (нет lost update)")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT q.business_task_id::text FROM delivery_queue q "
                        + "WHERE (q.exchange_state = 'MANUALLY_CLOSED') <> EXISTS "
                        + "(SELECT 1 FROM manual_closures mc WHERE mc.business_task_id = q.business_task_id)",
                String.class))
                .as("состояние MANUALLY_CLOSED существует тогда и только тогда, когда есть запись закрытия")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT business_task_id::text FROM delivery_queue WHERE exchange_state = 'MANUALLY_CLOSED' "
                        + "AND (next_attempt_at IS NOT NULL OR pending_trigger IS NOT NULL "
                        + "OR pending_operator_id IS NOT NULL)", String.class))
                .as("закрытое задание не имеет отправляемого состояния и отложенного ручного триггера")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT h.business_task_id::text FROM task_history h "
                        + "JOIN task_history c ON c.business_task_id = h.business_task_id "
                        + "AND c.event_type = 'MANUALLY_CLOSED' "
                        + "WHERE h.event_type = 'OPERATION_SENT' AND h.id > c.id", String.class))
                .as("после подтверждённого закрытия нет отправок")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT COALESCE(r.business_task_id, h.business_task_id)::text "
                        + "FROM (SELECT business_task_id, count(*) c FROM received_results GROUP BY 1) r "
                        + "FULL OUTER JOIN (SELECT business_task_id, count(*) c FROM task_history "
                        + "WHERE event_type IN ('RESULT_RECEIVED', 'RESULT_RECOVERED') GROUP BY 1) h "
                        + "ON h.business_task_id = r.business_task_id "
                        + "WHERE COALESCE(r.c, 0) <> COALESCE(h.c, 0)", String.class))
                .as("каждое сохранённое получение результата имеет ровно одно событие истории")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT COALESCE(k.subject_task_id, h.business_task_id)::text "
                        + "FROM (SELECT subject_task_id, count(*) c FROM action_keys WHERE action = 'RETRY' "
                        + "GROUP BY 1) k "
                        + "FULL OUTER JOIN (SELECT business_task_id, count(*) c FROM task_history "
                        + "WHERE event_type = 'RETRY_REQUESTED' GROUP BY 1) h "
                        + "ON h.business_task_id = k.subject_task_id "
                        + "WHERE COALESCE(k.c, 0) <> COALESCE(h.c, 0)", String.class))
                .as("каждый применённый ключ retry имеет ровно одно событие RETRY_REQUESTED")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT business_task_id::text FROM task_history WHERE event_type = 'MANUALLY_CLOSED' "
                        + "GROUP BY business_task_id HAVING count(*) > 1", String.class))
                .as("событие MANUALLY_CLOSED не дублируется")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT COALESCE(k.subject_task_id, c.business_task_id)::text "
                        + "FROM (SELECT subject_task_id, count(*) c FROM action_keys "
                        + "WHERE action = 'MANUAL_CLOSE' GROUP BY 1) k "
                        + "FULL OUTER JOIN manual_closures c ON c.business_task_id = k.subject_task_id "
                        + "WHERE COALESCE(k.c, 0) <> CASE WHEN c.business_task_id IS NULL THEN 0 ELSE 1 END",
                String.class))
                .as("первое закрытие расходует ровно один ключ; повторы ключей не создают")
                .isEmpty();
        assertThat(jdbc.queryForList(
                "SELECT business_task_id::text FROM delivery_queue WHERE exchange_state NOT IN "
                        + "('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT', 'ACTION_REQUIRED', "
                        + "'MANUALLY_CLOSED', 'PROCESSING_COMPLETED')", String.class))
                .as("невозможные состояния обмена отсутствуют")
                .isEmpty();
    }

    // ---------------------------------------------------------------------
    // Конкурентный запуск
    // ---------------------------------------------------------------------

    /** Действие, которое может бросить исключение; исход гонки — null (успех) либо исключение. */
    protected interface ThrowingAction {
        void run() throws Exception;
    }

    /** Все задачи стартуют одновременно; результат — список исходов по потокам. */
    protected static List<Object> runConcurrently(ThrowingAction... actions) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(actions.length);
        try {
            CountDownLatch ready = new CountDownLatch(actions.length);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (ThrowingAction action : actions) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        action.run();
                        return null;
                    } catch (Exception e) {
                        return e;
                    }
                }));
            }
            ready.await();
            start.countDown();
            List<Object> outcomes = new ArrayList<>();
            for (Future<Object> future : futures) {
                outcomes.add(future.get(90, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    protected static ThrowingAction[] repeat(ThrowingAction action, int times) {
        ThrowingAction[] actions = new ThrowingAction[times];
        java.util.Arrays.fill(actions, action);
        return actions;
    }

    protected static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Управляемые часы: instant подвигается вручную, зона всегда UTC. */
    protected static final class TestClock extends Clock {
        private Instant instant;

        TestClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }

    /** Изоляция между тестами на разделяемом контейнере без ручной очистки. */
    @BeforeEach
    void cleanSharedDatabase() {
        jdbc(dataSource()).update("TRUNCATE tasks, users CASCADE");
        jdbc(dataSource()).update("DELETE FROM reconciliation_cursor");
    }
}
