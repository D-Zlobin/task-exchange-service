package com.secreate.backend.regression.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * S06-WP06-02-11 — гонка ручного повтора и ручного закрытия через параллельные
 * HTTP-запросы к полному серверному стеку (П14.4–5): при любом чередовании
 * фиксируется единое сериализуемое состояние — одно закрытие с первой
 * причиной, отсутствие отправок после подтверждённого закрытия и ровно один
 * расходованный ключ на принятый retry; принятый retry доставляет синхронно
 * до закрытия, отклонённый не оставляет следов. Планировщики заглушены,
 * гонка идёт на уровне сериализованных транзакций действий.
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-delay=PT10M",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
class RetryCloseRaceRegressionTest extends RegressionApiTestBase {

    @Test
    void s06Wp060211_concurrentRetryAndCloseStaySerializableAcrossRounds() throws Exception {
        String operator = login("operator", "operator-password");
        int rounds = 6;
        ExecutorService pool = Executors.newFixedThreadPool(2 * rounds);
        try {
            for (int round = 1; round <= rounds; round++) {
                UUID taskId = insertPendingResultTask();

                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                String retryKey = "s06-race-retry-" + UUID.randomUUID();
                String reason = "Считать выполненным, раунд " + round;

                Future<Integer> retryFuture = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId), retryKey)
                                    .cookie(session(operator)))
                            .andReturn().getResponse().getStatus();
                });
                Future<Integer> closeFuture = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return mockMvc.perform(withKey(
                                    post("/api/operator/tasks/{id}/manual-close", taskId),
                                    "s06-race-close-" + UUID.randomUUID())
                                    .cookie(session(operator))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"reason\":\"" + reason + "\"}"))
                            .andReturn().getResponse().getStatus();
                });
                ready.await();
                start.countDown();
                int retryStatus = retryFuture.get(60, TimeUnit.SECONDS);
                int closeStatus = closeFuture.get(60, TimeUnit.SECONDS);

                assertThat(closeStatus).as("раунд %s: закрытие без фактического успеха разрешено", round)
                        .isEqualTo(200);
                assertThat(retryStatus).as("раунд %s: retry либо принят, либо отклонён закрытием", round)
                        .isIn(200, 409);

                boolean retryAccepted = retryStatus == 200;
                assertThat(queueState(taskId)).as("раунд %s: единое состояние очереди", round)
                        .isEqualTo("MANUALLY_CLOSED");
                assertThat(pendingTrigger(taskId)).as("раунд %s: закрытие убрало отправляемый триггер", round)
                        .isNull();
                assertThat(longCount("SELECT count(*) FROM manual_closures WHERE business_task_id = ?", taskId))
                        .as("раунд %s: ровно одно ручное закрытие", round).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT reason FROM manual_closures WHERE business_task_id = ?",
                        String.class, taskId)).isEqualTo(reason);
                assertThat(longCount("SELECT count(*) FROM task_history WHERE business_task_id = ?"
                        + " AND event_type = 'MANUALLY_CLOSED'", taskId))
                        .as("раунд %s: событие закрытия одно", round).isEqualTo(1);
                assertThat(longCount("SELECT count(*) FROM task_history WHERE business_task_id = ?"
                        + " AND event_type = 'RETRY_REQUESTED'", taskId))
                        .as("раунд %s: accepted retry даёт ровно одно событие", round)
                        .isEqualTo(retryAccepted ? 1 : 0);
                assertThat(longCount("SELECT count(*) FROM action_keys WHERE subject_task_id = ?"
                        + " AND action = 'RETRY'", taskId))
                        .as("раунд %s: ключ retry расходован только при принятом действии", round)
                        .isEqualTo(retryAccepted ? 1 : 0);
                // Отправки после подтверждённого закрытия нет: принятый retry доставляет
                // синхронно до закрытия (ровно одна MANUAL_RETRY-операция), отклонённый
                // retry не оставляет операций вовсе.
                assertThat(longCount("SELECT count(*) FROM delivery_operations WHERE business_task_id = ?",
                        taskId))
                        .as("раунд %s: отправок после закрытия нет", round)
                        .isEqualTo(retryAccepted ? 1 : 0);
                if (retryAccepted) {
                    assertThat(jdbcTemplate.queryForObject(
                            "SELECT trigger FROM delivery_operations WHERE business_task_id = ?",
                            String.class, taskId)).isEqualTo("MANUAL_RETRY");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private UUID insertPendingResultTask() {
        UUID businessTaskId = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at)"
                        + " VALUES (?, '00000000-0000-0000-0000-000000000001', ?, 'Гонка повтора и закрытия', ?)",
                businessTaskId, "Гонка " + businessTaskId, now);
        jdbcTemplate.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_RESULT', NULL, 1, ?)",
                businessTaskId, now);
        return businessTaskId;
    }

    private String queueState(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, businessTaskId);
    }

    private String pendingTrigger(UUID businessTaskId) {
        return jdbcTemplate.query("SELECT pending_trigger FROM delivery_queue WHERE business_task_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, businessTaskId);
    }

    private long longCount(String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }
}
