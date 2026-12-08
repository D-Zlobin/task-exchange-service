package com.secreate.backend.operator.actions;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Instant;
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
 * Гонки ручных действий на реальной PostgreSQL 16 (WP-03-10, main-db §6.2–6.3):
 * параллельные retry с одним и разными ключами, параллельные закрытия с той
 * же и разными причинами и встречная гонка retry/close. Сериализация —
 * блокировки строк tasks и delivery_queue; итоговое состояние всегда
 * сериализуемо: без дублей ключей, событий и отправляемого состояния после
 * подтверждённого закрытия.
 */
class OperatorTaskActionsConcurrencyPostgresTest extends OperatorActionsTestDatabase {

    private static final Instant T0 = Instant.parse("2026-12-08T13:00:00Z");

    private record Env(DataSource dataSource, JdbcTemplate jdbc, OperatorTaskActionService service,
                       UUID initiatorId, String operatorLogin) {
    }

    private Env env() {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        String operatorLogin = "operator-race-" + UUID.randomUUID();
        insertUser(jdbc, operatorLogin, "OPERATOR");
        UUID initiatorId = insertUser(jdbc, "initiator-race-" + UUID.randomUUID(), "INITIATOR");
        return new Env(dataSource, jdbc, service(dataSource, new TestClock(T0)), initiatorId, operatorLogin);
    }

    /** Все задачи стартуют одновременно; результат — список исходов (null — успех, иначе исключение). */
    private List<Object> runConcurrently(int threads, ThrowingAction[] actions) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                ThrowingAction action = actions[i];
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
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

    private ThrowingAction[] repeat(ThrowingAction action, int times) {
        ThrowingAction[] actions = new ThrowingAction[times];
        java.util.Arrays.fill(actions, action);
        return actions;
    }

    @Test
    void parallelRetriesWithSameKeyProduceSingleActionAndSingleEvent() throws Exception {
        Env env = env();
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);
        String key = "race-retry-" + UUID.randomUUID();

        List<Object> outcomes = runConcurrently(8, repeat(
                () -> env.service().retry(env.operatorLogin(), taskId, key), 8));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(env.jdbc(), taskId)).containsExactly("RETRY_REQUESTED");
        QueueRow queue = queueRow(env.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(queue.pendingTrigger()).isEqualTo("MANUAL_RETRY");
    }

    @Test
    void parallelRetriesWithDifferentKeysAreSeparateIntentionalActions() throws Exception {
        Env env = env();
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);
        int threads = 4;
        ThrowingAction[] actions = new ThrowingAction[threads];
        for (int i = 0; i < threads; i++) {
            String key = "race-retry-distinct-" + i + "-" + UUID.randomUUID();
            actions[i] = () -> env.service().retry(env.operatorLogin(), taskId, key);
        }

        List<Object> outcomes = runConcurrently(threads, actions);

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(actionKeys(env.jdbc(), taskId)).hasSize(threads);
        assertThat(historyEventTypes(env.jdbc(), taskId)).hasSize(threads)
                .allSatisfy(type -> assertThat(type).isEqualTo("RETRY_REQUESTED"));
    }

    @Test
    void parallelClosesWithSameKeyProduceSingleClosureAndSingleEvent() throws Exception {
        Env env = env();
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);
        String key = "race-close-" + UUID.randomUUID();

        List<Object> outcomes = runConcurrently(8, repeat(
                () -> env.service().manualClose(env.operatorLogin(), taskId, key, "Причина гонки"), 8));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(closureRow(env.jdbc(), taskId)).isNotNull();
        assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(env.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
        QueueRow queue = queueRow(env.jdbc(), taskId);
        assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
        assertThat(queue.nextAttemptAt()).isNull();
    }

    @Test
    void parallelClosesWithDifferentReasonsHaveExactlyOneWinner() throws Exception {
        Env env = env();
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);

        List<Object> outcomes = runConcurrently(2, new ThrowingAction[]{
                () -> env.service().manualClose(env.operatorLogin(), taskId, "race-a-" + UUID.randomUUID(), "Причина А"),
                () -> env.service().manualClose(env.operatorLogin(), taskId, "race-b-" + UUID.randomUUID(), "Причина Б")});

        List<Object> failures = outcomes.stream().filter(java.util.Objects::nonNull).toList();
        assertThat(failures).hasSize(1);
        assertThat(failures.get(0)).isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
            assertThat(e.status()).isEqualTo(409);
            assertThat(e.code()).isEqualTo("CONFLICT");
        });
        ClosureRow closure = closureRow(env.jdbc(), taskId);
        assertThat(closure.reason()).isIn("Причина А", "Причина Б");
        assertThat(actionKeys(env.jdbc(), taskId)).hasSize(1);
        assertThat(historyEventTypes(env.jdbc(), taskId)).containsExactly("MANUALLY_CLOSED");
    }

    @Test
    void retryVsCloseRaceNeverLeavesSendableStateAfterConfirmedClose() throws Exception {
        Env env = env();
        for (int iteration = 0; iteration < 15; iteration++) {
            UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);
            String retryKey = "race-r-" + UUID.randomUUID();
            String closeKey = "race-c-" + UUID.randomUUID();

            List<Object> outcomes = runConcurrently(2, new ThrowingAction[]{
                    () -> env.service().retry(env.operatorLogin(), taskId, retryKey),
                    () -> env.service().manualClose(env.operatorLogin(), taskId, closeKey, "Гонка retry и close")});

            for (Object outcome : outcomes) {
                if (outcome != null) {
                    // Допустим только проигрыш retry после подтверждённого закрытия.
                    assertThat(outcome).isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                        assertThat(e.status()).isEqualTo(409);
                        assertThat(e.code()).isEqualTo("INVALID_STATE_TRANSITION");
                    });
                }
            }
            // Закрытие подтверждено в любом порядке гонки: очередь не отправляема,
            // отложенный ручной триггер снят, повторных отправок не будет.
            QueueRow queue = queueRow(env.jdbc(), taskId);
            assertThat(queue.exchangeState()).isEqualTo("MANUALLY_CLOSED");
            assertThat(queue.nextAttemptAt()).isNull();
            assertThat(queue.pendingTrigger()).isNull();
            assertThat(queue.pendingOperatorId()).isNull();
            assertThat(closureRow(env.jdbc(), taskId)).isNotNull();
        }
    }

    @Test
    void parallelCloseAndRetryReplayKeepSingleClosure() throws Exception {
        Env env = env();
        UUID taskId = insertTaskWithQueue(env.jdbc(), env.initiatorId(), "PENDING_RESULT", 1, null);
        String retryKey = "race-mix-r-" + UUID.randomUUID();
        env.service().retry(env.operatorLogin(), taskId, retryKey);
        String closeKey = "race-mix-c-" + UUID.randomUUID();

        // Одновременно: закрытие, повтор прежнего retry (replay) и повторное закрытие с той же причиной.
        List<Object> outcomes = runConcurrently(3, new ThrowingAction[]{
                () -> env.service().manualClose(env.operatorLogin(), taskId, closeKey, "Итоговая причина"),
                () -> env.service().retry(env.operatorLogin(), taskId, retryKey),
                () -> env.service().manualClose(env.operatorLogin(), taskId, closeKey, "Итоговая причина")});

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(closureRow(env.jdbc(), taskId)).isNotNull();
        assertThat(historyEventTypes(env.jdbc(), taskId))
                .containsExactly("RETRY_REQUESTED", "MANUALLY_CLOSED");
        assertThat(queueRow(env.jdbc(), taskId).exchangeState()).isEqualTo("MANUALLY_CLOSED");
    }
}
