package com.secreate.backend.regression.api;

import com.secreate.backend.regression.api.support.ScriptedEmulatorServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-02-05 — восстановление после перезапуска основного приложения в
 * полном стеке (П04.1–5): задание создано в первом контексте Spring Boot,
 * контекст закрыт и поднят заново ({@code @DirtiesContext} после каждого
 * метода, разделяемая PostgreSQL 16 сохраняет данные), после чего планировщик
 * нового контекста сам доводит сохранённую запись очереди до подтверждения
 * приёма без повторного создания задания пользователем.
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-delay=100",
        "secreate.delivery.scheduler-initial-delay=PT5S",
        "secreate.delivery.retry-base-delay=PT0.2S",
        "secreate.delivery.retry-max-delay=PT5S",
        "secreate.delivery.retry-jitter=0",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RestartRecoveryRegressionTest extends RegressionApiTestBase {

    private static final ScriptedEmulatorServer EMULATOR = ScriptedEmulatorServer.start(
            ScriptedEmulatorServer.DeliveryScript.AcceptEcho.INSTANCE);

    @DynamicPropertySource
    static void emulatorProperties(DynamicPropertyRegistry registry) {
        registry.add("secreate.delivery.emulator-base-url", EMULATOR::baseUrl);
        registry.add("secreate.reconciliation.emulator-base-url", EMULATOR::baseUrl);
    }

    @AfterAll
    static void stopEmulator() {
        EMULATOR.close();
    }

    private UUID businessTaskId;

    /** Данные переживают смену контекстов: перечистка между методами отключена. */
    @Override
    void cleanBusinessTables() {
        // no-op: первый метод чистит вручную, второй читает состояние первого.
    }

    @Test
    @Order(1)
    void s06Wp060205_createTaskBeforeRestart() throws Exception {
        jdbcTemplate.update("TRUNCATE TABLE tasks, creation_keys, delivery_queue, delivery_operations,"
                + " received_results, manual_closures, action_keys, task_history,"
                + " inbound_errors, inbound_error_attempts, reconciliation_runs, reconciliation_findings CASCADE");
        jdbcTemplate.update("DELETE FROM reconciliation_cursor");

        String initiator = login("initiator", "initiator-password");
        businessTaskId = createTask(initiator, "Задание до перезапуска", "s06-restart-" + UUID.randomUUID());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId)).isEqualTo("PENDING_SEND");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE business_task_id = ?",
                Long.class, businessTaskId)).isZero();
    }

    @Test
    @Order(2)
    void queueEntrySurvivesRestartAndSchedulerCompletesDeliveryWithoutRecreation() {
        // Сохранённость задания, истории и очереди после перезапуска приложения.
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE event_type = 'TASK_CREATED'", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM delivery_queue", Long.class)).isEqualTo(1);

        // Планировщик нового контекста доводит сохранённую запись без действий пользователя.
        awaitUntil(() -> Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT accepted_at IS NOT NULL FROM tasks", Boolean.class)), Duration.ofSeconds(30));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue", String.class)).isEqualTo("PENDING_RESULT");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE trigger = 'SCHEDULER' AND attempt_no = 1",
                Long.class)).isEqualTo(1);
        // Повторного создания задания и второго события истории не произошло.
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE event_type = 'TASK_CREATED'", Long.class)).isEqualTo(1);
    }
}
