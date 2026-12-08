package com.secreate.backend.qa.step3;

import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.domain.TaskCommandException;
import com.secreate.backend.task.command.domain.TaskCommandService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * П14.1 на реальной PostgreSQL 16: параллельные одинаковые запросы создания
 * с одним ключом идемпотентности дают ровно одно задание; намеренно разные
 * ключи — отдельные задания; повтор ключа с другим содержимым отклоняется.
 * Проверяются отсутствие дублей заданий, единственный исходный элемент
 * очереди и стартовые события истории ровно по одному разу.
 */
class TaskCreationRaceQaPostgresTest extends Step3QaPostgresTestBase {

    @Test
    void parallelCreationsWithSameKeyProduceExactlyOneTask() throws Exception {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        String initiator = "qa-create-" + UUID.randomUUID();
        insertUser(jdbc, initiator, "INITIATOR");
        TaskCommandService service = taskCommandService(dataSource);
        String key = "qa-race-create-" + UUID.randomUUID();
        TaskCreateRequest request = new TaskCreateRequest("Гонка создания", "Одинаковое содержимое", null, null);

        List<Object> outcomes = runConcurrently(repeat(
                () -> service.createOrReplay(initiator, key, request), 8));

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        assertThat(countRows(jdbc, "tasks")).isEqualTo(1);
        assertThat(countRows(jdbc, "delivery_queue")).isEqualTo(1);
        assertThat(countRows(jdbc, "creation_keys")).isEqualTo(1);
        UUID taskId = jdbc.queryForObject("SELECT business_task_id FROM tasks", UUID.class);
        // Стартовые события истории записаны ровно один раз.
        assertThat(historyEventTypes(jdbc, taskId)).containsExactly("TASK_CREATED", "QUEUED");
        // Очередь в исходном состоянии, готова к автоматической отправке.
        QueueRow queue = queueRow(jdbc, taskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(queue.attemptCount()).isZero();
        assertGlobalInvariants(jdbc);
    }

    @Test
    void parallelCreationsWithDistinctKeysProduceSeparateTasks() throws Exception {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        String initiator = "qa-create-distinct-" + UUID.randomUUID();
        insertUser(jdbc, initiator, "INITIATOR");
        TaskCommandService service = taskCommandService(dataSource);
        TaskCreateRequest request = new TaskCreateRequest("Одинаковые поля", "Совпадение не объединяет", null, null);

        ThrowingAction[] actions = new ThrowingAction[4];
        for (int i = 0; i < actions.length; i++) {
            String key = "qa-race-distinct-" + i + "-" + UUID.randomUUID();
            actions[i] = () -> service.createOrReplay(initiator, key, request);
        }

        List<Object> outcomes = runConcurrently(actions);

        assertThat(outcomes).allSatisfy(outcome -> assertThat(outcome).isNull());
        // Намеренно открытые черновики — четыре самостоятельных задания.
        assertThat(countRows(jdbc, "tasks")).isEqualTo(4);
        assertThat(countRows(jdbc, "delivery_queue")).isEqualTo(4);
        assertThat(countRows(jdbc, "creation_keys")).isEqualTo(4);
        assertGlobalInvariants(jdbc);
    }

    @Test
    void sameKeyWithDifferentContentConflictsWithoutSecondTask() throws Exception {
        DataSource dataSource = dataSource();
        JdbcTemplate jdbc = jdbc(dataSource);
        String initiator = "qa-create-conflict-" + UUID.randomUUID();
        insertUser(jdbc, initiator, "INITIATOR");
        TaskCommandService service = taskCommandService(dataSource);
        String key = "qa-race-conflict-" + UUID.randomUUID();
        service.createOrReplay(initiator, key, new TaskCreateRequest("Исходное", "Первое содержимое", null, null));

        TaskCreateRequest changed = new TaskCreateRequest("Исходное", "Другое содержимое", null, null);
        List<Object> outcomes = runConcurrently(repeat(
                () -> service.createOrReplay(initiator, key, changed), 4));

        assertThat(outcomes).allSatisfy(outcome ->
                assertThat(outcome).isInstanceOfSatisfying(TaskCommandException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code().name()).isEqualTo("IDEMPOTENCY_CONFLICT");
                }));
        assertThat(countRows(jdbc, "tasks")).isEqualTo(1);
        assertThat(countRows(jdbc, "creation_keys")).isEqualTo(1);
        assertGlobalInvariants(jdbc);
    }
}
