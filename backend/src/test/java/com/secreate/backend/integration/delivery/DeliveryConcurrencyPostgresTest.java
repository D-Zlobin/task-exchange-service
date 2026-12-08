package com.secreate.backend.integration.delivery;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Конкурентность воркеров доставки на реальной PostgreSQL 16: блокировка
 * SELECT ... FOR UPDATE SKIP LOCKED не даёт двум воркерам отправить одну
 * запись одновременно, а ручное закрытие сериализуется с отправкой на уровне
 * строки очереди — отправок после подтверждённого закрытия не возникает
 * (main-db §6.2–6.3). Подменный эмулятор фиксирует конкурентность запросов.
 */
class DeliveryConcurrencyPostgresTest extends DeliveryTestDatabase {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");
    private static final String ERROR_503 = "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\","
            + "\"message\":\"Временный отказ\",\"path\":\"/external-api/tasks\"}";

    @Test
    void parallelWorkersNeverSendSameEntrySimultaneously() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(
                new FakeEmulatorServer.ResponseScript.Fixed(503, ERROR_503, 300),
                new FakeEmulatorServer.ResponseScript.Fixed(503, ERROR_503, 300))) {
            DataSourceHolder data = newData();
            UUID first = insertTaskWithQueue(data.jdbc, data.initiatorId, "Задание A", "Описание", now());
            UUID second = insertTaskWithQueue(data.jdbc, data.initiatorId, "Задание B", "Описание", now());
            TestClock clock = new TestClock(T0);

            int workers = 2;
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);
                    start.await();
                    return worker.processDue();
                }));
            }
            start.countDown();
            int totalProcessed = 0;
            for (Future<Integer> future : futures) {
                totalProcessed += future.get(30, TimeUnit.SECONDS);
            }
            pool.shutdownNow();

            assertThat(totalProcessed).isEqualTo(2);
            assertThat(fake.requestCount()).isEqualTo(2);
            // Каждая запись отправляется ровно одним воркером: по заданию
            // конкурентности нет, параллельно идут отправки разных записей.
            assertThat(fake.maxConcurrencyByTask().values()).containsOnly(1);
            List<UUID> sentTaskIds = fake.captured().stream()
                    .map(request -> extractBusinessTaskId(request.body()))
                    .toList();
            assertThat(sentTaskIds).containsExactlyInAnyOrder(first, second);
            for (UUID taskId : List.of(first, second)) {
                QueueRow queue = queueRow(data.jdbc, taskId);
                assertThat(queue.exchangeState()).isEqualTo("PENDING_RETRY");
                assertThat(queue.attemptCount()).isEqualTo(1);
            }
        }
    }

    @Test
    void singleEntryIsClaimedByExactlyOneOfManyWorkers() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(
                new FakeEmulatorServer.ResponseScript.Fixed(503, ERROR_503, 400))) {
            DataSourceHolder data = newData();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Одно задание", "Описание", now());
            TestClock clock = new TestClock(T0);

            int workers = 5;
            ExecutorService pool = Executors.newFixedThreadPool(workers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);
                    start.await();
                    return worker.processDue();
                }));
            }
            start.countDown();
            int totalProcessed = 0;
            for (Future<Integer> future : futures) {
                totalProcessed += future.get(30, TimeUnit.SECONDS);
            }
            pool.shutdownNow();

            assertThat(totalProcessed).isEqualTo(1);
            assertThat(fake.requestCount()).isEqualTo(1);
            assertThat(queueRow(data.jdbc, taskId).attemptCount()).isEqualTo(1);
        }
    }

    @Test
    void manuallyClosedAndInactiveStatesAreExcludedFromSending() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSourceHolder data = newData();
            TestClock clock = new TestClock(T0);
            UUID operatorId = insertOperator(data.jdbc);
            OffsetDateTime now = now();

            UUID manuallyClosed = insertTaskWithQueue(data.jdbc, data.initiatorId, "Закрыто", "Описание", now);
            UUID pendingResult = insertTaskWithQueue(data.jdbc, data.initiatorId, "Ожидает результата", "Описание", now);
            UUID actionRequired = insertTaskWithQueue(data.jdbc, data.initiatorId, "Требует действия", "Описание", now);
            UUID completed = insertTaskWithQueue(data.jdbc, data.initiatorId, "Завершено", "Описание", now);

            closeInTransaction(data.dataSource, manuallyClosed, operatorId, now);
            setState(data.jdbc, pendingResult, "PENDING_RESULT");
            setState(data.jdbc, actionRequired, "ACTION_REQUIRED");
            setState(data.jdbc, completed, "PROCESSING_COMPLETED");
            // PENDING_RETRY с созревшим next_attempt_at, но с закрытием:
            // предикат планировщика исключает запись независимо от состояния.
            UUID closedRetry = insertTaskWithQueue(data.jdbc, data.initiatorId, "Закрытый повтор", "Описание", now);
            data.jdbc.update("UPDATE delivery_queue SET exchange_state = 'PENDING_RETRY', "
                            + "next_attempt_at = ? WHERE business_task_id = ?",
                    Timestamp.from(T0.minusSeconds(1)), closedRetry);
            closeInTransaction(data.dataSource, closedRetry, operatorId, now);
            data.jdbc.update("UPDATE delivery_queue SET exchange_state = 'PENDING_RETRY', "
                            + "next_attempt_at = ? WHERE business_task_id = ?",
                    Timestamp.from(T0.minusSeconds(1)), closedRetry);

            assertThat(processor(data.dataSource, fake.baseUrl(), clock, 25).processDue()).isZero();
            assertThat(fake.requestCount()).isZero();
            for (UUID taskId : List.of(manuallyClosed, closedRetry, pendingResult, actionRequired, completed)) {
                assertThat(queueRow(data.jdbc, taskId).attemptCount()).isZero();
            }
        }
    }

    @Test
    void closeCommittedBeforeClaimExcludesEntry() throws Exception {
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(FakeEmulatorServer.ResponseScript.AcceptEcho.INSTANCE)) {
            DataSourceHolder data = newData();
            TestClock clock = new TestClock(T0);
            UUID operatorId = insertOperator(data.jdbc);
            OffsetDateTime now = now();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Закрыто до тика", "Описание", now);

            // Транзакция закрытия держит блокировку строки очереди до коммита:
            // тик планировщика не может даже выбрать запись.
            try (Connection connection = data.dataSource.getConnection()) {
                connection.setAutoCommit(false);
                lockQueueRow(connection, taskId);
                ExecutorService ticker = Executors.newSingleThreadExecutor();
                Future<Integer> tick = ticker.submit(
                        () -> processor(data.dataSource, fake.baseUrl(), clock, 25).processDue());
                assertThat(tick.get(30, TimeUnit.SECONDS)).isZero();
                ticker.shutdownNow();
                assertThat(fake.requestCount()).isZero();

                applyClosure(connection, taskId, operatorId, now);
                connection.commit();
            }
            assertThat(queueRow(data.jdbc, taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(queueRow(data.jdbc, taskId).attemptCount()).isZero();
            assertThat(fake.requestCount()).isZero();
        }
    }

    @Test
    void closeDuringInFlightSendWaitsForLockAndAppliesAfter() throws Exception {
        // Сервер "теряет" ответ: клиент дождётся таймаута (300 мс), а закрытие,
        // начатое во время отправки, заблокируется на строке очереди и
        // применится только после коммита итога попытки.
        try (FakeEmulatorServer fake = FakeEmulatorServer.start(new FakeEmulatorServer.ResponseScript.Hang(5000))) {
            DataSourceHolder data = newData();
            TestClock clock = new TestClock(T0);
            UUID operatorId = insertOperator(data.jdbc);
            OffsetDateTime now = now();
            UUID taskId = insertTaskWithQueue(data.jdbc, data.initiatorId, "Гонка с закрытием", "Описание", now);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<Integer> tick = pool.submit(() -> {
                DeliveryProcessor worker = processor(data.dataSource, fake.baseUrl(), clock, 25);
                return worker.processDue();
            });
            // Закрытие начинается только после фактической отправки: запись
            // заблокирована воркером, и закрытие ждёт коммита итога попытки.
            awaitUntil(() -> fake.requestCount() == 1, Duration.ofSeconds(10));
            Future<?> closeFuture = pool.submit(() -> {
                closeInTransaction(data.dataSource, taskId, operatorId, now);
                return null;
            });

            assertThat(tick.get(30, TimeUnit.SECONDS)).isEqualTo(1);
            closeFuture.get(30, TimeUnit.SECONDS);
            pool.shutdownNow();

            // Отправка завершилась до коммита закрытия: попытка зафиксирована,
            // закрытие применилось после — отправок после закрытия нет.
            assertThat(fake.requestCount()).isEqualTo(1);
            QueueRow queue = queueRow(data.jdbc, taskId);
            assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(queue.attemptCount()).isEqualTo(1);
            assertThat(operations(data.jdbc, taskId).get(0).errorClass()).isEqualTo("TIMEOUT");
            assertThat(data.jdbc.queryForObject(
                    "SELECT count(*) FROM manual_closures WHERE business_task_id = ?", Long.class, taskId))
                    .isEqualTo(1);
        }
    }

    private void awaitUntil(java.util.function.BooleanSupplier condition, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Условие не выполнено за " + timeout);
    }

    /**
     * Транзакция ручного закрытия как в WP-03-10: блокировка строки очереди,
     * вставка manual_closures и переход в MANUALLY_CLOSED одним коммитом.
     */
    private void closeInTransaction(javax.sql.DataSource dataSource, UUID businessTaskId,
                                    UUID operatorId, OffsetDateTime closedAt) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            lockQueueRow(connection, businessTaskId);
            applyClosure(connection, businessTaskId, operatorId, closedAt);
            connection.commit();
        }
    }

    private void lockQueueRow(Connection connection, UUID businessTaskId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ? FOR UPDATE")) {
            statement.setObject(1, businessTaskId);
            statement.executeQuery();
        }
    }

    private void applyClosure(Connection connection, UUID businessTaskId,
                              UUID operatorId, OffsetDateTime closedAt) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                        + "VALUES (?, 'Причина закрытия', 'причина закрытия', ?, ?)")) {
            statement.setObject(1, businessTaskId);
            statement.setObject(2, operatorId);
            statement.setTimestamp(3, Timestamp.from(closedAt.toInstant()));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE delivery_queue SET exchange_state = 'MANUALLY_CLOSED', next_attempt_at = NULL, "
                        + "updated_at = ? WHERE business_task_id = ?")) {
            statement.setTimestamp(1, Timestamp.from(closedAt.toInstant()));
            statement.setObject(2, businessTaskId);
            statement.executeUpdate();
        }
    }

    private static UUID extractBusinessTaskId(String requestBody) {
        try {
            return UUID.fromString(com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(requestBody).get("businessTaskId").asText());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID insertOperator(JdbcTemplate jdbc) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'OPERATOR', 'Оператор', true, ?)",
                id, "op-" + UUID.randomUUID(), Timestamp.from(T0));
        return id;
    }

    private void setState(JdbcTemplate jdbc, UUID businessTaskId, String state) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = ?, next_attempt_at = NULL WHERE business_task_id = ?",
                state, businessTaskId);
    }

    private DataSourceHolder newData() {
        javax.sql.DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        return new DataSourceHolder(dataSource, jdbc, insertInitiator(jdbc, "dlv-" + UUID.randomUUID()));
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.ofInstant(T0, ZoneOffset.UTC);
    }

    private record DataSourceHolder(javax.sql.DataSource dataSource, JdbcTemplate jdbc, UUID initiatorId) {
    }
}
