package com.secreate.backend.task.command.domain;

import com.secreate.backend.task.command.TaskCommandPostgresTestBase;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.TaskCommandResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Реальная конкурентность на Testcontainers PostgreSQL: параллельные повторы
 * одного ключа сериализуются advisory-блокировкой (инициатор, ключ) — одно
 * задание, один элемент очереди, один ключ; параллельные изменённые поля
 * получают конфликт и не создают записей.
 */
class TaskCommandServiceConcurrencyPostgresTest extends TaskCommandPostgresTestBase {

    private static final int THREADS = 8;

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final TaskCommandService service = service(dataSource);

    private String login;
    private UUID initiatorId;

    @BeforeEach
    void createInitiator() {
        login = "conc-" + UUID.randomUUID();
        initiatorId = insertUser(jdbc, login);
    }

    @Test
    void parallelSameKeyCreatesExactlyOneTaskAndAllCallersGetIt() throws Exception {
        UUID draftId = UUID.randomUUID();

        List<TaskCommandResult> results = runInParallel(
                i -> service.createOrReplay(login, "key-parallel",
                        new com.secreate.backend.task.command.api.TaskCreateRequest(
                                "Параллельное задание", "Описание", draftId, null)));

        assertThat(results).hasSize(THREADS);
        assertThat(results.stream().filter(TaskCommandResult::created)).hasSize(1);
        UUID businessTaskId = results.get(0).details().businessTaskId();
        assertThat(results.stream().map(r -> r.details().businessTaskId())).containsOnly(businessTaskId);

        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
        assertThat(queueState(jdbc, businessTaskId).exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(historyEventTypes(jdbc, businessTaskId)).containsExactly("TASK_CREATED", "QUEUED");
    }

    @Test
    void parallelReplayAfterCommitReturnsSavedResultToAll() throws Exception {
        UUID businessTaskId = service.createOrReplay(login, "key-replay-all",
                request("одно", "два")).details().businessTaskId();

        List<TaskCommandResult> results = runInParallel(
                i -> service.createOrReplay(login, "key-replay-all", request("одно", "два")));

        assertThat(results).hasSize(THREADS);
        assertThat(results.stream().filter(TaskCommandResult::created)).isEmpty();
        assertThat(results.stream().map(r -> r.details().businessTaskId())).containsOnly(businessTaskId);
        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void parallelChangedFieldsGetConflictAndCreateNothing() throws Exception {
        UUID businessTaskId = service.createOrReplay(login, "key-conflict-parallel",
                request("исходное", "поля")).details().businessTaskId();

        List<Outcome> outcomes = runInParallel(i -> {
            try {
                service.createOrReplay(login, "key-conflict-parallel", request("изменённое", "поля"));
                return Outcome.SUCCESS;
            } catch (TaskCommandException e) {
                return e.code() == ErrorCode.IDEMPOTENCY_CONFLICT ? Outcome.CONFLICT : Outcome.OTHER;
            }
        });

        assertThat(outcomes).containsOnly(Outcome.CONFLICT);
        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentInitiatorsInParallelCreateIndependentTasks() throws Exception {
        String otherLogin = "conc-other-" + UUID.randomUUID();
        insertUser(jdbc, otherLogin);

        List<TaskCommandResult> results = runInParallel(i -> service.createOrReplay(
                i < THREADS / 2 ? login : otherLogin, "key-shared", request("общие поля", "двух инициаторов")));

        assertThat(results.stream().filter(TaskCommandResult::created)).hasSize(2);
        assertThat(results.stream().map(r -> r.details().businessTaskId()).distinct()).hasSize(2);
        assertThat(results.stream().map(r -> r.details().businessTaskId()))
                .allSatisfy(id -> assertThat(
                        results.stream().map(r -> r.details().businessTaskId()).filter(id::equals)).hasSize(THREADS / 2));
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    private <T> List<T> runInParallel(IntFunction<T> action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch ready = new CountDownLatch(THREADS);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                int index = i;
                Callable<T> task = () -> {
                    ready.countDown();
                    start.await(30, TimeUnit.SECONDS);
                    return action.apply(index);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private enum Outcome {
        SUCCESS,
        CONFLICT,
        OTHER
    }
}
