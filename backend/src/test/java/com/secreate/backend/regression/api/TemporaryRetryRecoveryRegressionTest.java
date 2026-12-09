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
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-02-04 — временные ошибки доставки в полном стеке: реальный
 * планировщик, реальные HTTP-коды 503 подменного эмулятора и реальное время.
 * Паузы повторов растут по экспоненте, число попыток не ограничено и не
 * сбрасывается, задание не переходит в постоянную ошибку; после восстановления
 * эмулятора очередь сама доводит задание до подтверждения приёма
 * (П07.2–3, П07.5–6, доменные правила повторов).
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-delay=100",
        "secreate.delivery.scheduler-initial-delay=100",
        "secreate.delivery.retry-base-delay=PT0.2S",
        "secreate.delivery.retry-max-delay=PT5S",
        "secreate.delivery.retry-jitter=0",
        "secreate.delivery.connect-timeout=PT0.5S",
        "secreate.delivery.read-timeout=PT1S",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
// Контекст с быстрым планировщиком закрывается после класса: иначе его тики
// продолжают захватывать записи общей разделяемой БД чужих классов набора.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TemporaryRetryRecoveryRegressionTest extends RegressionApiTestBase {

    private static final String ERROR_503 = "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\","
            + "\"message\":\"Временный отказ\",\"path\":\"/external-api/tasks\"}";

    private static final ScriptedEmulatorServer EMULATOR = ScriptedEmulatorServer.start(
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
            new ScriptedEmulatorServer.DeliveryScript.Fixed(503, ERROR_503),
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
    void s06Wp060204_temporaryFailuresRetryUnlimitedWithGrowingBackoffUntilAccepted() throws Exception {
        String initiator = login("initiator", "initiator-password");
        UUID businessTaskId = createTask(initiator, "Временные сбои", "s06-backoff-" + UUID.randomUUID());

        // Неограниченные временные повторы: дожидаемся пяти попыток без перевода в постоянную ошибку.
        awaitUntil(() -> queueAttempts(businessTaskId) >= 5, Duration.ofSeconds(30));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId)).isEqualTo("PENDING_RETRY");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_error_class FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId)).isEqualTo("TEMPORARY");

        List<OffsetDateTime> sentAt = jdbcTemplate.query(
                "SELECT sent_at FROM delivery_operations WHERE business_task_id = ? ORDER BY attempt_no",
                (rs, rowNum) -> rs.getObject("sent_at", OffsetDateTime.class), businessTaskId);
        assertThat(sentAt.size()).isGreaterThanOrEqualTo(5);
        // Экспоненциальный рост пауз: интервалы между отправками строго растут.
        for (int i = 2; i < 5; i++) {
            long previousGap = java.time.Duration.between(sentAt.get(i - 2), sentAt.get(i - 1)).toMillis();
            long gap = java.time.Duration.between(sentAt.get(i - 1), sentAt.get(i)).toMillis();
            assertThat(gap).as("пауза перед попыткой %s больше предыдущей", i + 1)
                    .isGreaterThan(previousGap);
        }

        // Восстановление эмулятора: очередь сама доводит задание до приёма.
        awaitUntil(() -> jdbcTemplate.queryForObject(
                "SELECT accepted_at IS NOT NULL FROM tasks WHERE business_task_id = ?",
                Boolean.class, businessTaskId), Duration.ofSeconds(40));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId)).isEqualTo("PENDING_RESULT");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'ACCEPTED'",
                Long.class, businessTaskId)).isEqualTo(1);

        long attempts = queueAttempts(businessTaskId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE business_task_id = ?",
                Long.class, businessTaskId)).isEqualTo(attempts);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE business_task_id = ? AND error_class IS NULL",
                Long.class, businessTaskId)).isEqualTo(1);

        // Подтверждённое задание не отправляется повторно.
        int requestsAfterAcceptance = EMULATOR.requestCount();
        Thread.sleep(800);
        assertThat(EMULATOR.requestCount()).as("нет отправок после подтверждения приёма")
                .isEqualTo(requestsAfterAcceptance);
    }

    private long queueAttempts(UUID businessTaskId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM delivery_queue WHERE business_task_id = ?",
                Long.class, businessTaskId);
        return value == null ? 0 : value;
    }
}
