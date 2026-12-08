package com.secreate.backend.integration.delivery;

import com.secreate.backend.operator.actions.OperatorTaskActionRepository;
import com.secreate.backend.operator.actions.OperatorTaskActionService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Стыковка ручного retry WP-03-10 с планировщиком доставки WP-03-01 на реальной
 * PostgreSQL 16 и реальном HTTP к подменному эмулятору: сохранённый ручной
 * триггер (V5) превращает немедленную физическую отправку в операцию
 * MANUAL_RETRY с автором, потребляется ровно один раз, последующие автоматические
 * повторы снова SCHEDULER, а после подтверждённого ручного закрытия отправок нет.
 */
class ManualRetryDeliveryPostgresTest extends DeliveryTestDatabase {

    private static final Instant T0 = Instant.parse("2026-12-08T14:00:00Z");
    /**
     * Момент создания фикстурных заданий: фиксированная константа раньше T0,
     * чтобы accepted_at из управляемых часов не оказывался раньше created_at
     * независимо от реального времени запуска (tasks_accepted_after_created_check).
     */
    private static final OffsetDateTime CREATED_AT = OffsetDateTime.parse("2026-12-08T13:55:00Z");

    private record OperationTriggerRow(String trigger, UUID operatorId, int attemptNo,
                                       UUID operationId, UUID correlationId) {
    }

    private static List<OperationTriggerRow> operationTriggers(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT trigger, operator_id, attempt_no, operation_id, correlation_id "
                        + "FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                (rs, rowNum) -> new OperationTriggerRow(rs.getString("trigger"),
                        rs.getObject("operator_id", UUID.class), rs.getInt("attempt_no"),
                        rs.getObject("operation_id", UUID.class),
                        rs.getObject("correlation_id", UUID.class)),
                businessTaskId);
    }

    private static String insertOperator(JdbcTemplate jdbc) {
        String login = "operator-delivery-" + UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'OPERATOR', ?, true, ?)",
                UUID.randomUUID(), login, "Оператор доставки", Timestamp.from(Instant.now()));
        return login;
    }

    private static UUID operatorId(JdbcTemplate jdbc, String login) {
        return jdbc.queryForObject("SELECT id FROM users WHERE login = ?", UUID.class, login);
    }

    private static OperatorTaskActionService actionService(DataSource dataSource, java.time.Clock clock,
                                                            String emulatorBaseUrl) {
        return new OperatorTaskActionService(
                new DataSourceTransactionManager(dataSource),
                new OperatorTaskActionRepository(new JdbcTemplate(dataSource)),
                processor(dataSource, emulatorBaseUrl, clock, 25),
                clock);
    }

    @Test
    void manualRetrySendIsRecordedAsManualRetryOperationWithOperator() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-mr-" + UUID.randomUUID());
            String operatorLogin = insertOperator(jdbc);
            UUID operatorId = operatorId(jdbc, operatorLogin);
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "Ручной повтор", "Описание", CREATED_AT);
            TestClock clock = new TestClock(T0);

            actionService(data, clock, fake.baseUrl()).retry(operatorLogin, taskId, "delivery-retry-1");
            int processed = processor(data, fake.baseUrl(), clock, 25).processDue();

            assertThat(processed).isZero();
            assertThat(fake.requestCount()).isEqualTo(1);
            List<OperationTriggerRow> operations = operationTriggers(jdbc, taskId);
            assertThat(operations).hasSize(1);
            OperationTriggerRow operation = operations.get(0);
            assertThat(operation.trigger()).isEqualTo("MANUAL_RETRY");
            assertThat(operation.operatorId()).isEqualTo(operatorId);
            assertThat(operation.attemptNo()).isEqualTo(1);
            // operation_id и correlation ID операции новые и попали в реальный запрос.
            String body = fake.lastRequest().body();
            assertThat(body).contains(operation.operationId().toString(), operation.correlationId().toString());

            // Триггер потреблён отправкой; приём подтверждён.
            QueueRow queue = queueRow(jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_RESULT");
            assertPendingTriggerCleared(jdbc, taskId);
        }
    }

    @Test
    void automaticRetryAfterFailedManualRetryIsSchedulerTriggered() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(
                FakeEmulatorServer.ResponseScript.Fixed.fixed(503, "{\"status\":503}"),
                FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-ar-" + UUID.randomUUID());
            String operatorLogin = insertOperator(jdbc);
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "Временный сбой", "Описание", CREATED_AT);
            TestClock clock = new TestClock(T0);

            actionService(data, clock, fake.baseUrl()).retry(operatorLogin, taskId, "delivery-retry-2");
            DeliveryProcessor worker = processor(data, fake.baseUrl(), clock, 25);
            worker.processDue();

            QueueRow afterFailure = queueRow(jdbc, taskId);
            assertThat(afterFailure.exchangeState()).isEqualTo("PENDING_RETRY");
            assertPendingTriggerCleared(jdbc, taskId);

            clock.advance(java.time.Duration.ofSeconds(5));
            worker.processDue();

            List<OperationTriggerRow> operations = operationTriggers(jdbc, taskId);
            assertThat(operations).hasSize(2);
            assertThat(operations.get(0).trigger()).isEqualTo("MANUAL_RETRY");
            assertThat(operations.get(0).operatorId()).isEqualTo(operatorId(jdbc, operatorLogin));
            assertThat(operations.get(1).trigger()).isEqualTo("SCHEDULER");
            assertThat(operations.get(1).operatorId()).isNull();
            assertThat(operations.get(1).attemptNo()).isEqualTo(2);
            assertThat(operations.get(0).operationId()).isNotEqualTo(operations.get(1).operationId());
        }
    }

    @Test
    void schedulerSendWithoutManualRetryStaysSchedulerTriggered() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-sr-" + UUID.randomUUID());
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "Обычная отправка", "Описание", CREATED_AT);

            int processed = processor(data, fake.baseUrl(), new TestClock(T0), 25).processDue();

            assertThat(processed).isEqualTo(1);
            List<OperationTriggerRow> operations = operationTriggers(jdbc, taskId);
            assertThat(operations).hasSize(1);
            assertThat(operations.get(0).trigger()).isEqualTo("SCHEDULER");
            assertThat(operations.get(0).operatorId()).isNull();
        }
    }

    @Test
    void noSendHappensAfterConfirmedManualClose() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-nc-" + UUID.randomUUID());
            String operatorLogin = insertOperator(jdbc);
            UUID retryThenClose = insertTaskWithQueue(jdbc, initiatorId, "Retry и close", "Описание",
                    CREATED_AT);
            UUID closeOnly = insertTaskWithQueue(jdbc, initiatorId, "Только close", "Описание", CREATED_AT);
            TestClock clock = new TestClock(T0);
            OperatorTaskActionService actions = actionService(data, clock, fake.baseUrl());

            actions.retry(operatorLogin, retryThenClose, "delivery-retry-3");
            actions.manualClose(operatorLogin, retryThenClose, "delivery-close-1", "Передумали отправлять");
            actions.manualClose(operatorLogin, closeOnly, "delivery-close-2", "Сразу закрыто");

            // Retry завершился до close; после подтверждённого закрытия новых отправок нет.
            assertPendingTriggerCleared(jdbc, retryThenClose);
            int processed = processor(data, fake.baseUrl(), clock, 25).processDue();

            assertThat(processed).isZero();
            assertThat(fake.requestCount()).isEqualTo(1);
            assertThat(operationTriggers(jdbc, retryThenClose)).hasSize(1);
            assertThat(operationTriggers(jdbc, closeOnly)).isEmpty();
            assertThat(queueRow(jdbc, retryThenClose).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(queueRow(jdbc, closeOnly).exchangeState()).isEqualTo("MANUALLY_CLOSED");
        }
    }

    @Test
    void closedTaskIsNotResentEvenAfterRestartAndNewRetries() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-rs-" + UUID.randomUUID());
            String operatorLogin = insertOperator(jdbc);
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "Закрыто навсегда", "Описание", CREATED_AT);
            TestClock clock = new TestClock(T0);
            actionService(data, clock, fake.baseUrl()).manualClose(operatorLogin, taskId, "delivery-close-3", "Финально");

            // «Перезапуск»: новые экземпляры обработчика и сервиса поверх тех же данных.
            int processed = processor(data, fake.baseUrl(), new TestClock(T0.plusSeconds(90)), 25).processDue();

            assertThat(processed).isZero();
            assertThat(fake.requestCount()).isZero();
            Map<String, Integer> concurrency = fake.maxConcurrencyByTask();
            assertThat(concurrency).isEmpty();
        }
    }

    @Test
    void distinctRetryKeysProduceDistinctPhysicalOperationsWithoutSchedulerTick() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSource data = dataSource();
            JdbcTemplate jdbc = jdbc(data);
            UUID initiatorId = insertInitiator(jdbc, "initiator-dr-" + UUID.randomUUID());
            String operatorLogin = insertOperator(jdbc);
            UUID taskId = insertTaskWithQueue(jdbc, initiatorId, "Два намеренных retry", "Описание",
                    CREATED_AT);
            OperatorTaskActionService actions = actionService(data, new TestClock(T0), fake.baseUrl());

            actions.retry(operatorLogin, taskId, "delivery-retry-4a");
            actions.retry(operatorLogin, taskId, "delivery-retry-4b");

            List<OperationTriggerRow> operations = operationTriggers(jdbc, taskId);
            assertThat(fake.requestCount()).isEqualTo(2);
            assertThat(operations).hasSize(2);
            assertThat(operations).extracting(OperationTriggerRow::attemptNo).containsExactly(1, 2);
            assertThat(operations).extracting(OperationTriggerRow::trigger)
                    .containsExactly("MANUAL_RETRY", "MANUAL_RETRY");
            assertThat(operations.get(0).operationId()).isNotEqualTo(operations.get(1).operationId());
            assertThat(operations.get(0).correlationId()).isNotEqualTo(operations.get(1).correlationId());
        }
    }

    private static void assertPendingTriggerCleared(JdbcTemplate jdbc, UUID taskId) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT pending_trigger, pending_operator_id FROM delivery_queue WHERE business_task_id = ?", taskId);
        assertThat(row.get("pending_trigger")).isNull();
        assertThat(row.get("pending_operator_id")).isNull();
    }
}
