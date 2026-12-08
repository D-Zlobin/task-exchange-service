package com.secreate.backend.integration.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Поведение исходящей доставки на реальной PostgreSQL 16 (Testcontainers) и
 * реальном HTTP к подменному эмулятору: подтверждение приёма, классификация
 * временных/постоянных сбоёв, экспоненциальные паузы с управляемыми часами,
 * журнал операций, перезапуск воркера и границы батча.
 */
class DeliveryProcessorPostgresTest extends DeliveryTestDatabase {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-08T00:00:00Z");
    private static final String ERROR_503 = "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\","
            + "\"message\":\"Внешний сервис временно недоступен\",\"path\":\"/external-api/tasks\"}";
    private static final String ERROR_422 = "{\"status\":422,\"code\":\"CONTENT_REJECTED\","
            + "\"message\":\"Содержимое задания отклонено\",\"path\":\"/external-api/tasks\"}";

    @Test
    void accepted202MovesQueueToPendingResultAndConfirmsAcceptance() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Отчёт за ноябрь", "Сформировать и передать", now());
            TestClock clock = new TestClock(T0);

            int processed = processor(data.dataSource, fake.baseUrl(), clock, 25).processDue();

            assertThat(processed).isEqualTo(1);
            QueueRow queue = queueRow(data.jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_RESULT");
            assertThat(queue.attemptCount()).isEqualTo(1);
            assertThat(queue.nextAttemptAt()).isNull();
            assertThat(queue.lastErrorClass()).isNull();
            assertThat(acceptedAt(data.jdbc, taskId)).isNotNull();

            List<OperationRow> operations = operations(data.jdbc, taskId);
            assertThat(operations).hasSize(1);
            OperationRow operation = operations.get(0);
            assertThat(operation.responseStatus()).isEqualTo("ACCEPTED");
            // jsonb канонизирует пробелы: сравниваем структуру, а не строку.
            assertThat(JSON.readTree(operation.responsePayload()).get("status").asText())
                    .isEqualTo("ACCEPTED");
            assertThat(operation.errorClass()).isNull();
            assertThat(operation.durationMs()).isNotNegative();

            FakeEmulatorServer.CapturedRequest request = fake.lastRequest();
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/external-api/tasks");
            assertThat(request.serviceToken()).isEqualTo("test-service-token");
            JsonNode body = JSON.readTree(request.body());
            assertThat(UUID.fromString(body.get("businessTaskId").asText())).isEqualTo(taskId);
            assertThat(body.get("title").asText()).isEqualTo("Отчёт за ноябрь");
            assertThat(body.get("description").asText()).isEqualTo("Сформировать и передать");
            assertThat(UUID.fromString(body.get("operationId").asText())).isEqualTo(operation.operationId());
            assertThat(UUID.fromString(body.get("correlationId").asText())).isEqualTo(operation.correlationId());
            assertThat(operation.operationId()).isNotEqualTo(operation.correlationId());
            assertThat(JSON.readTree(operation.requestPayload())).isEqualTo(body);

            assertThat(historyEventTypes(data.jdbc, taskId))
                    .containsExactly("OPERATION_SENT", "ACCEPTED");

            TaskDetails details = new TaskDetailsAssembler(data.jdbc).assemble(taskId);
            assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
            assertThat(details.acceptance().confirmed()).isTrue();
            assertThat(details.acceptance().confirmedAt()).isNotNull();
        }
    }

    @Test
    void temporary503RepeatsWithoutLimitAndBackoffGrowsExponentially() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.Fixed.fixed(503, ERROR_503))) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Задача 503", "Описание", now());
            TestClock clock = new TestClock(T0);
            DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);

            worker.processDue();
            QueueRow first = queueRow(data.jdbc, taskId);
            assertThat(first.exchangeState()).isEqualTo("PENDING_RETRY");
            assertThat(first.attemptCount()).isEqualTo(1);
            assertThat(first.lastErrorClass()).isEqualTo("TEMPORARY");
            assertThat(first.nextAttemptAt()).isEqualTo(OffsetDateTime.ofInstant(T0.plusSeconds(2), ZoneOffset.UTC));

            // Запись ещё не созрела: повторный тик ничего не отправляет.
            assertThat(worker.processDue()).isZero();
            assertThat(fake.requestCount()).isEqualTo(1);

            // "Перезапуск": новый воркер поверх сохранённой очереди с сохранённым счётчиком.
            clock.advance(Duration.ofSeconds(2));
            DeliveryProcessor restarted = processor(data.dataSource, fake.baseUrl(), clock, 25);
            restarted.processDue();
            QueueRow second = queueRow(data.jdbc, taskId);
            assertThat(second.exchangeState()).isEqualTo("PENDING_RETRY");
            assertThat(second.attemptCount()).isEqualTo(2);
            assertThat(second.lastErrorClass()).isEqualTo("TEMPORARY");
            assertThat(second.nextAttemptAt())
                    .isEqualTo(OffsetDateTime.ofInstant(T0.plusSeconds(6), ZoneOffset.UTC));

            List<OperationRow> operations = operations(data.jdbc, taskId);
            assertThat(operations).hasSize(2);
            assertThat(operations.get(0).attemptNo()).isEqualTo(1);
            assertThat(operations.get(1).attemptNo()).isEqualTo(2);
            assertThat(operations.get(0).operationId()).isNotEqualTo(operations.get(1).operationId());
            assertThat(operations.get(0).correlationId()).isNotEqualTo(operations.get(1).correlationId());
            for (OperationRow row : operations) {
                assertThat(row.errorClass()).isEqualTo("TEMPORARY_REJECT");
                assertThat(row.responseStatus()).isEqualTo("REJECTED_TEMPORARY");
                assertThat(row.responsePayload()).contains("TEMPORARILY_UNAVAILABLE");
            }
            assertThat(historyEventTypes(data.jdbc, taskId)).containsExactly(
                    "OPERATION_SENT", "TEMPORARY_FAILURE", "OPERATION_SENT", "TEMPORARY_FAILURE");
        }
    }

    @Test
    void permanent422StopsAutomaticSends() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.Fixed.fixed(422, ERROR_422))) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Постоянный отказ", "Описание", now());
            TestClock clock = new TestClock(T0);
            DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);

            worker.processDue();
            QueueRow queue = queueRow(data.jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("ACTION_REQUIRED");
            assertThat(queue.nextAttemptAt()).isNull();
            assertThat(queue.lastErrorClass()).isEqualTo("PERMANENT_CONTENT");

            List<OperationRow> operations = operations(data.jdbc, taskId);
            assertThat(operations).hasSize(1);
            assertThat(operations.get(0).errorClass()).isEqualTo("PERMANENT_CONTENT_REJECT");
            assertThat(operations.get(0).responseStatus()).isEqualTo("REJECTED_PERMANENT");
            assertThat(historyEventTypes(data.jdbc, taskId))
                    .containsExactly("OPERATION_SENT", "PERMANENT_FAILURE");

            clock.advance(Duration.ofDays(1));
            assertThat(worker.processDue()).isZero();
            assertThat(fake.requestCount()).isEqualTo(1);
        }
    }

    @Test
    void unparseableSynchronousResponsesArePermanent() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(
                FakeEmulatorServer.ResponseScript.Fixed.fixed(202, "not-a-json"),
                FakeEmulatorServer.ResponseScript.Fixed.fixed(202, "{\"status\":\"SOMETHING_ELSE\"}"),
                FakeEmulatorServer.ResponseScript.Fixed.fixed(200, "{\"businessTaskId\":\"x\",\"operationId\":\"y\",\"status\":\"ACCEPTED\"}"))) {
            DataSourceHolder data = newData();
            UUID garbage = insertTaskWithQueue(data.jdbc, data.initiatorId, "Мусор", "Описание", now());
            UUID wrongStatus = insertTaskWithQueue(data.jdbc, data.initiatorId, "Чужой статус", "Описание", now());
            UUID unexpected = insertTaskWithQueue(data.jdbc, data.initiatorId, "Статус 200", "Описание", now());
            TestClock clock = new TestClock(T0);
            DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);

            assertThat(worker.processDue()).isEqualTo(3);

            for (UUID taskId : List.of(garbage, wrongStatus, unexpected)) {
                QueueRow queue = queueRow(data.jdbc, taskId);
                assertThat(queue.exchangeState()).isEqualTo("ACTION_REQUIRED");
                assertThat(queue.nextAttemptAt()).isNull();
                assertThat(queue.lastErrorClass()).isEqualTo("PERMANENT_CONTENT");
                assertThat(operations(data.jdbc, taskId).get(0).errorClass())
                        .isEqualTo("UNPARSEABLE_RESPONSE");
            }
            assertThat(fake.requestCount()).isEqualTo(3);
        }
    }

    @Test
    void connectionRefusedIsTemporaryAndRetried() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        DataSourceHolder data = newData();
        UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Недоступность", "Описание", now());
        TestClock clock = new TestClock(T0);

        processor(data.dataSource, "http://127.0.0.1:" + closedPort, clock, 25).processDue();

        QueueRow queue = queueRow(data.jdbc, taskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_RETRY");
        assertThat(queue.lastErrorClass()).isEqualTo("TEMPORARY");
        assertThat(queue.nextAttemptAt()).isEqualTo(OffsetDateTime.ofInstant(T0.plusSeconds(2), ZoneOffset.UTC));
        OperationRow operation = operations(data.jdbc, taskId).get(0);
        assertThat(operation.errorClass()).isEqualTo("TEMPORARY_UNAVAILABLE");
        assertThat(operation.responseStatus()).isEqualTo("NO_RESPONSE");
    }

    @Test
    void readTimeoutIsTemporaryAndRetried() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(new FakeEmulatorServer.ResponseScript.Hang(1500))) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Таймаут", "Описание", now());
            TestClock clock = new TestClock(T0);

            processor(data.dataSource, fake.baseUrl(), clock, 25).processDue();

            QueueRow queue = queueRow(data.jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_RETRY");
            assertThat(queue.lastErrorClass()).isEqualTo("TEMPORARY");
            OperationRow operation = operations(data.jdbc, taskId).get(0);
            assertThat(operation.errorClass()).isEqualTo("TIMEOUT");
            assertThat(operation.durationMs()).isLessThan(1200);
        }
    }

    @Test
    void lostResponseIsTemporaryAndRetried() throws Exception {
        try (ResettingServer resetting = ResettingServer.start()) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Потеря ответа", "Описание", now());
            TestClock clock = new TestClock(T0);

            processor(data.dataSource, resetting.baseUrl(), clock, 25).processDue();

            QueueRow queue = queueRow(data.jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("PENDING_RETRY");
            assertThat(queue.lastErrorClass()).isEqualTo("TEMPORARY");
            assertThat(operations(data.jdbc, taskId).get(0).errorClass()).isEqualTo("LOST_RESPONSE");
            assertThat(resetting.handledConnections()).isEqualTo(1);
        }
    }

    @Test
    void batchLimitLeavesUnprocessedEntriesInQueue() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSourceHolder data = newData();
            UUID first = insertTaskWithQueue(data.jdbc, data.initiatorId, "Первое", "Описание", now());
            UUID second = insertTaskWithQueue(data.jdbc, data.initiatorId, "Второе", "Описание", now());
            UUID third = insertTaskWithQueue(data.jdbc, data.initiatorId, "Третье", "Описание", now());
            TestClock clock = new TestClock(T0);

            DeliveryProcessor limited = processor(data.dataSource, fake.baseUrl(), clock, 2);
            assertThat(limited.processDue()).isEqualTo(2);
            assertThat(fake.requestCount()).isEqualTo(2);

            long pending = data.jdbc.queryForObject(
                    "SELECT count(*) FROM delivery_queue WHERE exchange_state = 'PENDING_SEND'", Long.class);
            assertThat(pending).isEqualTo(1);
            // Порядок выборки планировщика не гарантирует порядок вставки:
            // обработаны любые две записи, одна осталась в очереди.
            List<String> states = List.of(first, second, third).stream()
                    .map(id -> queueRow(data.jdbc, id).exchangeState())
                    .toList();
            assertThat(states).containsExactlyInAnyOrder("PENDING_RESULT", "PENDING_RESULT", "PENDING_SEND");
        }
    }

    private DataSourceHolder newData() {
        javax.sql.DataSource dataSource = dataSource();
        return new DataSourceHolder(dataSource, jdbc(dataSource), insertInitiator(jdbc(dataSource), "dlv-" + UUID.randomUUID()));
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.ofInstant(T0, ZoneOffset.UTC);
    }

    private record DataSourceHolder(javax.sql.DataSource dataSource, JdbcTemplate jdbc, UUID initiatorId) {
    }
}
