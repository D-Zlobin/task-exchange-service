package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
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
 * Гонки действий над входящей ошибкой на реальной PostgreSQL 16 (main-db
 * §6.6): сериализация блокировкой строки inbound_errors. Параллельный
 * двойной клик reprocess с одним ключом даёт ровно одну попытку и одно
 * получение результата; встречные resolve с разными причинами завершаются
 * ровно одним решением, первое закрытие не переписывается.
 */
class InboundErrorActionsConcurrencyPostgresTest extends InboundErrorsPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private InboundErrorService service;
    private String operatorLogin;
    private UUID operatorId;
    private UUID initiatorId;

    @BeforeEach
    void setUp() {
        service = service(dataSource);
        operatorLogin = "operator-race-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
        initiatorId = insertUser(jdbc, "initiator-race-" + UUID.randomUUID(), Role.INITIATOR);
    }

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

    @Test
    void parallelReprocessWithSameKeyMakesSingleAttempt() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Гонка повтора", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        String payload = successMessage(resultId, taskId, UUID.randomUUID(), 1, utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки", payload, true, taskId, null, null, utcNow());

        ThrowingAction reprocess = () -> service.reprocess(operatorLogin, errorId, "race-key-1");
        List<Object> outcomes = runConcurrently(4, new ThrowingAction[]{reprocess, reprocess, reprocess, reprocess});

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(countRows(jdbc, "SELECT count(*) FROM inbound_error_attempts a"
                + " JOIN inbound_errors e ON e.id = a.inbound_error_id WHERE e.public_id = ?", errorId))
                .isEqualTo(1);
        assertThat(countRows(jdbc, "SELECT count(*) FROM action_keys k"
                + " JOIN inbound_errors e ON e.id = k.subject_error_id WHERE e.public_id = ?", errorId))
                .isEqualTo(1);
        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM inbound_errors WHERE public_id = ?",
                String.class, errorId)).isEqualTo("RESOLVED");
    }

    @Test
    void parallelResolveWithDifferentReasonsKeepsSingleResolution() throws Exception {
        UUID errorId = insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание", "{}", true,
                UUID.randomUUID(), null, null, utcNow());

        List<Object> outcomes = runConcurrently(2, new ThrowingAction[]{
                () -> service.resolve(operatorLogin, errorId, "race-key-2", "Первая причина"),
                () -> service.resolve(operatorLogin, errorId, "race-key-3", "Вторая причина")
        });

        long succeeded = outcomes.stream().filter(java.util.Objects::isNull).count();
        long conflicted = outcomes.stream()
                .filter(InboundErrorException.class::isInstance)
                .map(InboundErrorException.class::cast)
                .filter(e -> e.status() == 409 && "CONFLICT".equals(e.code()))
                .count();
        assertThat(succeeded).isEqualTo(1);
        assertThat(conflicted).isEqualTo(1);

        String storedReason = jdbc.queryForObject(
                "SELECT resolve_reason FROM inbound_errors WHERE public_id = ?", String.class, errorId);
        assertThat(storedReason).isIn("Первая причина", "Вторая причина");
        assertThat(jdbc.queryForObject("SELECT status FROM inbound_errors WHERE public_id = ?",
                String.class, errorId)).isEqualTo("RESOLVED");
        assertThat(countRows(jdbc, "SELECT count(*) FROM action_keys k"
                + " JOIN inbound_errors e ON e.id = k.subject_error_id WHERE e.public_id = ?", errorId))
                .isEqualTo(1);
    }

    @Test
    void parallelReprocessAndResolveAreSerializable() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Гонка повтора и решения", "PENDING_RESULT");
        String payload = successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1,
                utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки", payload, true, taskId, null, null, utcNow());

        List<Object> outcomes = runConcurrently(2, new ThrowingAction[]{
                () -> service.reprocess(operatorLogin, errorId, "race-key-4"),
                () -> service.resolve(operatorLogin, errorId, "race-key-5", "Закрыто оператором вручную")
        });

        // Оба исхода сериализуемы: либо reprocess успел первым (resolve — 409 или
        // повтор той же служебной причины), либо resolve первым (reprocess — 409).
        assertThat(outcomes).allSatisfy(outcome -> {
            if (outcome != null) {
                assertThat(outcome).isInstanceOf(InboundErrorException.class);
                assertThat(((InboundErrorException) outcome).status()).isEqualTo(409);
            }
        });
        var row = jdbc.queryForMap(
                "SELECT status, resolve_reason, linked_business_task_id FROM inbound_errors WHERE public_id = ?",
                errorId);
        assertThat(row.get("status")).isEqualTo("RESOLVED");
        long attempts = countRows(jdbc, "SELECT count(*) FROM inbound_error_attempts a"
                + " JOIN inbound_errors e ON e.id = a.inbound_error_id WHERE e.public_id = ?", errorId);
        long receipts = countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId);
        // Победивший reprocess оставляет одну попытку и одно получение; победивший
        // resolve не оставляет ни попыток, ни получений.
        if (row.get("linked_business_task_id") != null) {
            assertThat(attempts).isEqualTo(1);
            assertThat(receipts).isEqualTo(1);
        } else {
            assertThat(attempts).isZero();
            assertThat(receipts).isZero();
        }
    }
}
