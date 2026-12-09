package com.secreate.backend.regression.api;

import com.secreate.backend.regression.api.support.ScriptedEmulatorServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S06-WP06-02-10 — ручной повтор оператора сквозь полный стек: реальный
 * HTTP-запрос retry, действие синхронно выполняет немедленную доставку той же
 * сохранённой бизнес-операции и журналирует новый operation_id; повтор с тем
 * же ключом идемпотентен, намеренный новый retry с новым ключом создаёт
 * отдельную операцию (П14.3, доменные правила п.52, п.56–57).
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-delay=100",
        "secreate.delivery.scheduler-initial-delay=100",
        "secreate.delivery.retry-base-delay=PT0.2S",
        "secreate.delivery.retry-max-delay=PT5S",
        "secreate.delivery.retry-jitter=0",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
// Контекст с быстрым планировщиком закрывается после класса, чтобы его тики
// не захватывали записи очереди общей разделяемой БД соседних классов набора.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RetryEndToEndRegressionTest extends RegressionApiTestBase {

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

    @Test
    void s06Wp060210_manualRetryIsDeliveredByRealSchedulerWithIdempotentKeys() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String operator = login("operator", "operator-password");
        UUID taskId = createTask(initiator, "Ручной повтор", "s06-retry-" + UUID.randomUUID());

        // Автоматическая первая доставка подтверждена, результат ещё не получен.
        awaitUntil(() -> operationsCount(taskId) == 1, Duration.ofSeconds(15));
        assertQueueState(taskId, "PENDING_RESULT");

        // Первый ручной повтор: действие синхронно доставляет ту же операцию и
        // возвращает итоговое состояние; новый operation_id в журнале.
        String key1 = "s06-retry-k1-" + UUID.randomUUID();
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId), key1)
                        .cookie(session(operator)))
                .andExpect(status().isOk());
        awaitUntil(() -> operationsCount(taskId) == 2, Duration.ofSeconds(15));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'RETRY_REQUESTED'",
                Long.class, taskId)).isEqualTo(1);
        assertQueueState(taskId, "PENDING_RESULT");

        // Повтор того же действия с тем же ключом — без второго изменения.
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId), key1)
                        .cookie(session(operator)))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM action_keys WHERE subject_task_id = ? AND action = 'RETRY'",
                Long.class, taskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'RETRY_REQUESTED'",
                Long.class, taskId)).isEqualTo(1);
        Thread.sleep(400);
        assertThat(operationsCount(taskId)).as("идемпотентный повтор не создал операцию").isEqualTo(2);

        // Намеренный новый retry с новым ключом — отдельная намеренная операция.
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId),
                        "s06-retry-k2-" + UUID.randomUUID())
                        .cookie(session(operator)))
                .andExpect(status().isOk());
        awaitUntil(() -> operationsCount(taskId) == 3, Duration.ofSeconds(15));

        List<String> triggers = jdbcTemplate.queryForList(
                "SELECT trigger FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                String.class, taskId);
        assertThat(triggers).containsExactly("SCHEDULER", "MANUAL_RETRY", "MANUAL_RETRY");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations o JOIN users u ON u.id = o.operator_id"
                        + " WHERE o.business_task_id = ? AND o.trigger = 'MANUAL_RETRY'"
                        + " AND u.login = 'operator'", Long.class, taskId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT accepted_at IS NOT NULL FROM tasks WHERE business_task_id = ?",
                Boolean.class, taskId)).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'RETRY_REQUESTED'",
                Long.class, taskId)).isEqualTo(2);
    }

    private long operationsCount(UUID businessTaskId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE business_task_id = ?",
                Long.class, businessTaskId);
        return value == null ? 0 : value;
    }

    private void assertQueueState(UUID businessTaskId, String expected) {
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId)).isEqualTo(expected);
    }
}
