package com.secreate.backend.integration.reconciliation;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Сквозная проверка автоматической сверки WP-03-09 в полном контексте
 * приложения: реальный планировщик (@Scheduled, короткие delay для теста),
 * реальная PostgreSQL 16 и реальный HTTP к подменному эмулятору. Пропущенный
 * callback (сценарий MANUAL_RESULT_DELIVERY, П13) восстанавливается
 * плановым запуском без действий владельца и без ручного запуска; курсор и
 * журнал запусков сохраняются.
 */
@SpringBootTest(properties = {
        "secreate.reconciliation.scheduler-delay=100",
        "secreate.reconciliation.scheduler-initial-delay=100",
        "secreate.delivery.scheduler-initial-delay=PT10M"
})
class ReconciliationSchedulingApplicationTest {

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();
    private static final FakeReconciliationServer EMULATOR = FakeReconciliationServer.start();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void applicationProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("secreate.reconciliation.emulator-base-url", EMULATOR::baseUrl);
    }

    @AfterAll
    static void stopEmulator() {
        EMULATOR.close();
    }

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void scheduledReconciliationRecoversMissingResultWithoutOwnerAction() {
        UUID initiatorId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(java.time.Instant.now(), ZoneOffset.UTC);
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', 'Инициатор', true, ?)",
                initiatorId, "sched-" + UUID.randomUUID(), Timestamp.from(now.toInstant()));
        UUID taskId = UUID.randomUUID();
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, 'Автоматическая сверка', 'Описание', ?)",
                taskId, initiatorId, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_RESULT', NULL, 1, ?)",
                taskId, Timestamp.from(now.toInstant()));
        UUID resultId = UUID.randomUUID();

        // Результат есть во внешнем журнале, callback не приходил (MANUAL_RESULT_DELIVERY).
        EMULATOR.respondWithJournal(FakeReconciliationServer.journal(
                new FakeReconciliationServer.JournalItem(42,
                        "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + taskId + "\","
                                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                                + "\"outcome\":\"SUCCESS\",\"payload\":{\"done\":true},"
                                + "\"occurredAt\":\"2026-12-01T10:00:00Z\",\"sequence\":42}")));

        awaitUntil(() -> receiptCount(taskId) == 1, Duration.ofSeconds(20));

        // Получение записано каналом сверки со ссылкой на плановый запуск.
        String source = jdbc.queryForObject(
                "SELECT source FROM received_results WHERE business_task_id = ?", String.class, taskId);
        assertThat(source).isEqualTo("RECONCILIATION");
        String mode = jdbc.queryForObject(
                "SELECT r.mode FROM reconciliation_runs r JOIN received_results rr"
                        + " ON rr.reconciliation_run_id = r.run_id WHERE rr.business_task_id = ?",
                String.class, taskId);
        assertThat(mode).isEqualTo("SCHEDULED");
        String queueState = jdbc.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?", String.class, taskId);
        assertThat(queueState).isEqualTo("PROCESSING_COMPLETED");
        Long findings = jdbc.queryForObject(
                "SELECT count(*) FROM reconciliation_findings f JOIN received_results rr"
                        + " ON rr.reconciliation_run_id = f.run_id"
                        + " WHERE rr.business_task_id = ? AND f.type = 'MISSING_INBOUND_RESULT'",
                Long.class, taskId);
        assertThat(findings).isEqualTo(1);

        awaitUntil(() -> cursorAtLeast(42), Duration.ofSeconds(10));
        Long completed = jdbc.queryForObject(
                "SELECT count(*) FROM reconciliation_runs WHERE status = 'COMPLETED'", Long.class);
        assertThat(completed).isGreaterThanOrEqualTo(1);

        // Повторные тики не создают неконтролируемых побочных эффектов: получение одно.
        awaitUntil(() -> EMULATOR.requestCount() >= 3, Duration.ofSeconds(10));
        assertThat(receiptCount(taskId)).isEqualTo(1);
    }

    private long receiptCount(UUID taskId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, taskId);
        return count == null ? 0 : count;
    }

    private boolean cursorAtLeast(long value) {
        List<Long> values = jdbc.query("SELECT last_external_seq FROM reconciliation_cursor WHERE id = 1",
                (rs, rowNum) -> rs.getLong(1));
        return !values.isEmpty() && values.get(0) >= value;
    }

    private void awaitUntil(BooleanSupplier condition, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError("Условие не выполнено за " + timeout);
        }
    }
}
