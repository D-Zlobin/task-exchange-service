package com.secreate.backend.regression.unit.history;

import com.secreate.backend.task.query.api.HistoryEntry;
import com.secreate.backend.task.query.api.HistoryEventType;
import com.secreate.backend.task.query.domain.HistoryProjector;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.HistoryRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Модульные проверки проекции внутренних событий task_history на пользовательский
 * контракт истории (WP-06-01, docs/spec/02-domain-rules.md): понятные сообщения
 * без stack trace и внутренних деталей обмена, ссылка исправленной копии на
 * исходное задание, различие каналов получения результата, авторы событий.
 */
class HistoryProjectionUnitTest {

    private static final OffsetDateTime AT =
            OffsetDateTime.of(2026, 12, 8, 10, 15, 30, 0, ZoneOffset.UTC);

    private final HistoryProjector projector = new HistoryProjector();

    private static HistoryRow row(String eventType, String actorKind, String actorLogin) {
        return new HistoryRow(1L, eventType, AT, actorKind, actorLogin, null,
                UUID.randomUUID(), null, UUID.randomUUID(), null, null);
    }

    @Test
    @DisplayName("S06-WP06-01-01: автор записи — логин пользователя либо технический SYSTEM")
    void authorIsUserLoginOrSystem() {
        HistoryEntry byUser = projector.project(row("TASK_CREATED", "USER", "initiator-a")).orElseThrow();
        assertThat(byUser.author()).isEqualTo("initiator-a");
        assertThat(byUser.at()).isEqualTo(AT);

        HistoryEntry bySystem = projector.project(row("TASK_CREATED", "SYSTEM", null)).orElseThrow();
        assertThat(bySystem.author()).isEqualTo("SYSTEM");

        // USER без логина не должен раскрывать пустого автора — только SYSTEM.
        HistoryEntry userWithoutLogin = projector.project(row("TASK_CREATED", "USER", null)).orElseThrow();
        assertThat(userWithoutLogin.author()).isEqualTo("SYSTEM");
    }

    @Test
    @DisplayName("S06-WP06-01-02: исправленная копия ссылается на исходное задание")
    void correctedCopyCarriesOriginTaskLink() {
        UUID origin = UUID.randomUUID();
        String detail = "{\"correctedFromTaskId\":\"" + origin + "\"}";

        HistoryEntry plain = projector.project(row("TASK_CREATED", "USER", "initiator-a")).orElseThrow();
        assertThat(plain.type()).isEqualTo(HistoryEventType.TASK_CREATED);
        assertThat(plain.message()).isEqualTo("Задание создано");
        assertThat(plain.businessTaskId()).isNull();

        HistoryRow correctedRow = new HistoryRow(2L, "TASK_CREATED", AT, "USER", "initiator-a",
                null, null, detail, null, null, null);
        HistoryEntry corrected = projector.project(correctedRow).orElseThrow();
        assertThat(corrected.type()).isEqualTo(HistoryEventType.CORRECTED_COPY_CREATED);
        assertThat(corrected.businessTaskId()).isEqualTo(origin);
        assertThat(corrected.message()).isEqualTo("Создана исправленная копия задания");
    }

    @Test
    @DisplayName("S06-WP06-01-03: результат по callback и сверке даёт разные понятные сообщения")
    void resultMessagesDifferByChannelAndOutcomeIsSanitized() {
        HistoryRow callbackSuccess = new HistoryRow(3L, "RESULT_RECEIVED", AT, "SYSTEM", null,
                null, null, null, UUID.randomUUID(), "SUCCESS", null);
        assertThat(projector.project(callbackSuccess).orElseThrow().message())
                .isEqualTo("Получен результат исполнения");

        HistoryRow recovered = new HistoryRow(4L, "RESULT_RECOVERED", AT, "SYSTEM", null,
                null, null, null, UUID.randomUUID(), "SUCCESS", null);
        HistoryEntry recoveredEntry = projector.project(recovered).orElseThrow();
        assertThat(recoveredEntry.type()).isEqualTo(HistoryEventType.RESULT_RECEIVED);
        assertThat(recoveredEntry.message()).isEqualTo("Результат исполнения получен и восстановлен сверкой");
        assertThat(recoveredEntry.resultId()).isNotNull();

        HistoryRow failure = new HistoryRow(5L, "RESULT_RECEIVED", AT, "SYSTEM", null,
                null, null, null, UUID.randomUUID(), "FAILURE", "Ошибка исполнения");
        HistoryEntry failureEntry = projector.project(failure).orElseThrow();
        assertThat(failureEntry.type()).isEqualTo(HistoryEventType.EXECUTION_ERROR);
        assertThat(failureEntry.message()).isEqualTo("Ошибка исполнения");
        assertThat(failureEntry.message()).doesNotContain("Exception", "at com.", "stack");

        HistoryRow failureWithoutMessage = new HistoryRow(6L, "RESULT_RECEIVED", AT, "SYSTEM", null,
                null, null, null, UUID.randomUUID(), "FAILURE", null);
        assertThat(projector.project(failureWithoutMessage).orElseThrow().message())
                .isEqualTo("Внешнее исполнение завершилось ошибкой");
    }

    @Test
    @DisplayName("S06-WP06-01-04: внутренние события очереди в пользовательскую историю не проецируются")
    void internalQueueEventsAreNotProjected() {
        assertThat(projector.project(row("QUEUED", "SYSTEM", null))).isEmpty();
        assertThat(projector.project(row("OPERATION_SENT", "SYSTEM", null))).isEmpty();
        assertThat(projector.project(row("TEMPORARY_FAILURE", "SYSTEM", null))).isEmpty();
        assertThat(projector.project(row("ERROR_RESOLVED", "SYSTEM", null))).isEmpty();
        assertThat(projector.project(row("SOMETHING_NEW", "SYSTEM", null))).isEmpty();

        Optional<HistoryEntry> acceptance = projector.project(row("ACCEPTED", "SYSTEM", null));
        assertThat(acceptance).isPresent();
        assertThat(acceptance.orElseThrow().type()).isEqualTo(HistoryEventType.ACCEPTANCE_CONFIRMED);

        Optional<HistoryEntry> manualClose = projector.project(row("MANUALLY_CLOSED", "USER", "operator-a"));
        assertThat(manualClose.orElseThrow().type()).isEqualTo(HistoryEventType.MANUAL_CLOSE);
        assertThat(manualClose.orElseThrow().author()).isEqualTo("operator-a");
    }
}
