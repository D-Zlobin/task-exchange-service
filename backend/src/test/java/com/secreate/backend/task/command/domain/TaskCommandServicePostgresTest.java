package com.secreate.backend.task.command.domain;

import com.secreate.backend.task.command.TaskCommandPostgresTestBase;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.TaskCommandResult;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.api.TaskDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Правила создания заданий на реальной PostgreSQL: атомарная запись
 * задание+очередь+ключ+история, идемпотентный повтор и конфликт полей,
 * независимость заданий с совпадающими бизнес-полями, начальное
 * представление без ложного успеха.
 */
class TaskCommandServicePostgresTest extends TaskCommandPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final TaskCommandService service = service(dataSource);

    private String login;
    private UUID initiatorId;

    @BeforeEach
    void createInitiator() {
        login = "svc-" + UUID.randomUUID();
        initiatorId = insertUser(jdbc, login);
    }

    @Test
    void createsTaskWithInitialNonSuccessState() {
        TaskCommandResult result = service.createOrReplay(login, "key-create", request("Название", "Описание"));

        assertThat(result.created()).isTrue();
        TaskDetails details = result.details();
        assertThat(details.businessTaskId()).isNotNull();
        assertThat(details.title()).isEqualTo("Название");
        assertThat(details.description()).isEqualTo("Описание");
        assertThat(details.initiatorLogin()).isEqualTo(login);
        assertThat(details.correctedFromTaskId()).isNull();
        assertThat(details.createdAt()).isNotNull();
        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.acceptance().confirmedAt()).isNull();
        assertThat(details.requiredAction().type()).isEqualTo(TaskDetails.RequiredAction.RequiredActionType.NONE);
        assertThat(details.requiredAction().message()).isNull();
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED);
        assertThat(details.actualResult().payload()).isNull();
        assertThat(details.actualResult().userMessage()).isNull();
        assertThat(details.manualClose()).isNull();
    }

    @Test
    void persistsTaskQueueKeyAndHistoryAtomically() {
        UUID businessTaskId = service.createOrReplay(login, "key-atomic", request("t", "d")).details().businessTaskId();

        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);

        QueueState queue = queueState(jdbc, businessTaskId);
        assertThat(queue.exchangeState()).isEqualTo("PENDING_SEND");
        assertThat(queue.attemptCount()).isZero();
        assertThat(queue.nextAttemptAt()).isNull();

        assertThat(historyEventTypes(jdbc, businessTaskId))
                .containsExactly("TASK_CREATED", "QUEUED");
    }

    @Test
    void replaysSameKeyAndFields() {
        TaskCommandResult first = service.createOrReplay(login, "key-replay", request("одно", "два"));
        TaskCommandResult second = service.createOrReplay(login, "key-replay", request("одно", "два"));

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.details().businessTaskId()).isEqualTo(first.details().businessTaskId());
        assertThat(second.details().title()).isEqualTo("одно");
        assertThat(second.details().userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);

        assertThat(countTasks(jdbc, first.details().businessTaskId())).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void replayMatchesRegardlessOfDraftIdCase() {
        UUID draftId = UUID.randomUUID();
        TaskCommandResult first = service.createOrReplay(login, "key-canonical",
                request("одно", "два", draftId, null));
        UUID upperCasedDraft = UUID.fromString(draftId.toString().toUpperCase());

        TaskCommandResult second = service.createOrReplay(login, "key-canonical",
                request("одно", "два", upperCasedDraft, null));

        assertThat(second.created()).isFalse();
        assertThat(second.details().businessTaskId()).isEqualTo(first.details().businessTaskId());
    }

    @Test
    void rejectsSameKeyWithChangedTitleDescriptionDraftOrOrigin() {
        UUID draftId = UUID.randomUUID();
        UUID businessTaskId = service.createOrReplay(login, "key-conflict",
                request("одно", "два", draftId, null)).details().businessTaskId();

        assertConflict(() -> service.createOrReplay(login, "key-conflict", request("изменено", "два")));
        assertConflict(() -> service.createOrReplay(login, "key-conflict", request("одно", "изменено")));
        assertConflict(() -> service.createOrReplay(login, "key-conflict",
                request("одно", "два", UUID.randomUUID(), null)));
        assertConflict(() -> service.createOrReplay(login, "key-conflict",
                request("одно", "два", draftId, UUID.randomUUID())));

        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
        assertThat(historyEventTypes(jdbc, businessTaskId)).containsExactly("TASK_CREATED", "QUEUED");
    }

    @Test
    void differentKeysWithIdenticalBusinessFieldsCreateIndependentTasks() {
        TaskCommandResult first = service.createOrReplay(login, "key-a", request("одинаковое", "поля"));
        TaskCommandResult second = service.createOrReplay(login, "key-b", request("одинаковое", "поля"));

        assertThat(second.created()).isTrue();
        assertThat(second.details().businessTaskId()).isNotEqualTo(first.details().businessTaskId());
        assertThat(countTasksByInitiator(jdbc, initiatorId)).isEqualTo(2);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(2);
        assertThat(queueState(jdbc, second.details().businessTaskId()).exchangeState()).isEqualTo("PENDING_SEND");
    }

    @Test
    void sameKeyForDifferentInitiatorsIsIndependent() {
        String otherLogin = "svc-other-" + UUID.randomUUID();
        insertUser(jdbc, otherLogin);

        TaskCommandResult first = service.createOrReplay(login, "shared-key", request("t", "d"));
        TaskCommandResult second = service.createOrReplay(otherLogin, "shared-key", request("t", "d"));

        assertThat(second.created()).isTrue();
        assertThat(second.details().businessTaskId()).isNotEqualTo(first.details().businessTaskId());
    }

    @Test
    void unknownInitiatorIsRejectedWith401() {
        assertThatThrownBy(() -> service.createOrReplay("no-such-user", "key-x", request("t", "d")))
                .isInstanceOfSatisfying(TaskCommandException.class, e -> {
                    assertThat(e.status()).isEqualTo(401);
                    assertThat(e.code()).isEqualTo(ErrorCode.UNAUTHORIZED);
                });
    }

    @Test
    void correctedCopyFromEligibleOwnPermanentContentTaskIsCreated() {
        UUID originId = insertOriginTask(initiatorId, "ACTION_REQUIRED", "PERMANENT_CONTENT");

        TaskCommandResult result = service.createOrReplay(login, "key-copy",
                request("Исправленное", "Новое описание", UUID.randomUUID(), originId));

        assertThat(result.created()).isTrue();
        TaskDetails details = result.details();
        assertThat(details.correctedFromTaskId()).isEqualTo(originId);
        assertThat(details.businessTaskId()).isNotEqualTo(originId);
        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);
        assertThat(historyCreatedDetail(jdbc, details.businessTaskId()))
                .isEqualTo("{\"correctedFromTaskId\": \"" + originId + "\"}");
        assertThat(historyEventTypes(jdbc, details.businessTaskId()))
                .containsExactly("TASK_CREATED", "QUEUED");

        String originTitle = jdbc.queryForObject("SELECT title FROM tasks WHERE business_task_id = ?",
                String.class, originId);
        assertThat(originTitle).isEqualTo("Исходное задание");
    }

    @Test
    void correctedCopyFromOwnTaskWithoutPermanentContentErrorIsRejected() {
        UUID pending = insertOriginTask(initiatorId, "PENDING_SEND", null);
        UUID temporary = insertOriginTask(initiatorId, "ACTION_REQUIRED", "TEMPORARY");
        UUID waitingResult = insertOriginTask(initiatorId, "PENDING_RESULT", null);

        assertInvalidState(() -> copyOf(pending));
        assertInvalidState(() -> copyOf(temporary));
        assertInvalidState(() -> copyOf(waitingResult));
    }

    @Test
    void correctedCopyFromForeignOrMissingTaskIs404WithoutDisclosure() {
        String foreignLogin = "svc-foreign-" + UUID.randomUUID();
        UUID foreignInitiator = insertUser(jdbc, foreignLogin);
        UUID eligibleForeign = insertOriginTask(foreignInitiator, "ACTION_REQUIRED", "PERMANENT_CONTENT");

        assertNotFound(() -> copyOf(eligibleForeign));
        assertNotFound(() -> copyOf(UUID.randomUUID()));
    }

    @Test
    void rejectedCopyDoesNotConsumeKey() {
        UUID missingOrigin = UUID.randomUUID();
        assertNotFound(() -> service.createOrReplay(login, "key-reuse",
                request("t", "d", null, missingOrigin)));

        UUID pendingOrigin = insertOriginTask(initiatorId, "PENDING_SEND", null);
        assertInvalidState(() -> service.createOrReplay(login, "key-reuse",
                request("t", "d", null, pendingOrigin)));

        TaskCommandResult retry = service.createOrReplay(login, "key-reuse", request("t", "d"));
        assertThat(retry.created()).isTrue();
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void replayOfCorrectedCopyReturnsSameCopy() {
        UUID originId = insertOriginTask(initiatorId, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        TaskCreateRequest copyRequest = request("Исправленное", "Новое описание", UUID.randomUUID(), originId);

        TaskCommandResult first = service.createOrReplay(login, "key-copy-replay", copyRequest);
        TaskCommandResult second = service.createOrReplay(login, "key-copy-replay", copyRequest);

        assertThat(second.created()).isFalse();
        assertThat(second.details().businessTaskId()).isEqualTo(first.details().businessTaskId());
        assertThat(second.details().correctedFromTaskId()).isEqualTo(originId);
        assertThat(countTasksByInitiator(jdbc, initiatorId)).isEqualTo(2);
    }

    private TaskCommandResult copyOf(UUID originId) {
        return service.createOrReplay(login, "key-copy-of-" + originId,
                request("Исправленное", "Новое описание", UUID.randomUUID(), originId));
    }

    private void assertConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(TaskCommandException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT);
                });
    }

    private void assertInvalidState(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(TaskCommandException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION);
                });
    }

    private void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(TaskCommandException.class, e -> {
                    assertThat(e.status()).isEqualTo(404);
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                });
    }

    private UUID insertOriginTask(UUID initiatorId, String exchangeState, String lastErrorClass) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, 'Исходное задание', 'Исходное описание', ?)",
                businessTaskId, initiatorId, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, attempt_count, "
                        + "last_error_class, updated_at) VALUES (?, ?, 1, ?, ?)",
                businessTaskId, exchangeState, lastErrorClass, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }
}
