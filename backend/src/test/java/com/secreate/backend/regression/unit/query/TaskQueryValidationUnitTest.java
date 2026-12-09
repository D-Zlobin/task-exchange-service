package com.secreate.backend.regression.unit.query;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.query.api.TaskPage;
import com.secreate.backend.task.query.domain.TaskQueryException;
import com.secreate.backend.task.query.domain.TaskQueryService;
import com.secreate.backend.task.query.persistence.TaskQueryRepository;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.ListPage;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.TaskFactRow;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.TaskListCriteria;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Модульные проверки валидации параметров read API заданий (WP-06-01): пагинация
 * и сортировка по умолчанию и с границами, ISO-8601/UTC-окно периода, enum-фильтры
 * ролей, безопасные отказы 400/404 без раскрытия чужих данных и без stack trace
 * (docs/spec/02-domain-rules.md §"Основные данные"; П02.3, П02.8).
 */
class TaskQueryValidationUnitTest {

    private final TaskQueryRepository repository = mock(TaskQueryRepository.class);
    private final TaskQueryService service = new TaskQueryService(repository);

    @Test
    @DisplayName("S06-WP06-01-12: пагинация по умолчанию page=0 size=20 и сортировка от новых к старым")
    void defaultsApplyPageZeroSizeTwentyDescending() {
        when(repository.list(any())).thenReturn(new ListPage<>(List.of(), 0));

        TaskPage page = service.list("initiator-a", false, Map.of());

        assertThat(page.page()).isZero();
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.totalElements()).isZero();
        assertThat(page.totalPages()).isZero();
        assertThat(page.content()).isEmpty();

        TaskListCriteria criteria = captureCriteria();
        assertThat(criteria.managerView()).isFalse();
        assertThat(criteria.initiatorLogin()).isEqualTo("initiator-a");
        assertThat(criteria.page()).isZero();
        assertThat(criteria.size()).isEqualTo(20);
        assertThat(criteria.ascending()).isFalse();
    }

    @Test
    @DisplayName("S06-WP06-01-13: явные page/size/sort применяются, размер страницы в границах 1..100")
    void explicitPaginationAndSortAreApplied() {
        when(repository.list(any())).thenReturn(new ListPage<>(List.of(), 250));

        TaskPage page = service.list("manager-a", true,
                Map.of("page", "2", "size", "50", "sort", "createdAt,asc"));

        assertThat(page.page()).isEqualTo(2);
        assertThat(page.size()).isEqualTo(50);
        assertThat(page.totalPages()).isEqualTo(5);
        TaskListCriteria criteria = captureCriteria();
        assertThat(criteria.page()).isEqualTo(2);
        assertThat(criteria.size()).isEqualTo(50);
        assertThat(criteria.ascending()).isTrue();

        service.list("manager-a", true, Map.of("size", "1"));
        assertThat(captureCriteria().size()).isEqualTo(1);
        service.list("manager-a", true, Map.of("size", "100"));
        assertThat(captureCriteria().size()).isEqualTo(100);
    }

    @Test
    @DisplayName("S06-WP06-01-14: невалидные page/size/sort отклоняются 400 с fieldErrors до обращения к БД")
    void invalidPaginationParametersAreRejectedBeforeRepositoryAccess() {
        assertValidationError(() -> service.list("initiator-a", false, Map.of("page", "-1")), "page");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("page", "abc")), "page");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("size", "0")), "size");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("size", "101")), "size");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("size", "many")), "size");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("sort", "title,asc")), "sort");
        assertValidationError(() -> service.list("initiator-a", false,
                Map.of("page", "-1", "size", "0", "sort", "bad")), "page", "size", "sort");
        verify(repository, never()).list(any());
    }

    @Test
    @DisplayName("S06-WP06-01-15: ISO-8601 окно периода действует только у руководителя и валидируется")
    void managerPeriodWindowIsValidatedAndInitiatorPeriodIsIgnored() {
        when(repository.list(any())).thenReturn(new ListPage<>(List.of(), 0));

        service.list("manager-a", true, Map.of(
                "from", "2026-12-01T00:00:00Z", "to", "2026-12-02T00:00:00+03:00"));
        TaskListCriteria criteria = captureCriteria();
        assertThat(criteria.from()).isEqualTo(OffsetDateTime.parse("2026-12-01T00:00:00Z"));
        assertThat(criteria.to()).isEqualTo(OffsetDateTime.parse("2026-12-02T00:00:00+03:00"));

        // Инициатору параметры периода чужого общего реестра недоступны — молча игнорируются.
        service.list("initiator-a", false, Map.of("from", "2026-12-01T00:00:00Z"));
        assertThat(captureCriteria().from()).isNull();

        assertValidationError(() -> service.list("manager-a", true,
                Map.of("from", "2026-12-03T00:00:00Z", "to", "2026-12-01T00:00:00Z")), "from");
        assertValidationError(() -> service.list("manager-a", true, Map.of("from", "вчера")), "from");
    }

    @Test
    @DisplayName("S06-WP06-01-16: enum-фильтры валидируются; фильтры руководителя инициатору недоступны")
    void enumFiltersAreValidatedAndRoleScoped() {
        when(repository.list(any())).thenReturn(new ListPage<>(List.of(), 0));

        service.list("initiator-a", false, Map.of("status", "DONE"));
        assertThat(captureCriteria().status()).isEqualTo("DONE");
        assertValidationError(() -> service.list("initiator-a", false, Map.of("status", "BOGUS")), "status");

        service.list("manager-a", true, Map.of("exchangeState", "PENDING_SEND"));
        assertThat(captureCriteria().exchangeState()).isEqualTo("PENDING_SEND");
        assertValidationError(() -> service.list("manager-a", true, Map.of("exchangeState", "BOGUS")), "exchangeState");
        assertValidationError(() -> service.list("manager-a", true, Map.of("actualOutcome", "MAYBE")), "actualOutcome");

        // Инициатору фильтры общего реестра недоступны — недопустимое значение игнорируется без ошибки.
        service.list("initiator-a", false, Map.of("exchangeState", "BOGUS"));
        assertThat(captureCriteria().exchangeState()).isNull();
    }

    @Test
    @DisplayName("S06-WP06-01-17: чужая карточка инициатору даёт 404 без раскрытия, руководителю доступна")
    void foreignTaskDetailsAreNotFoundForInitiatorButVisibleToManager() {
        UUID taskId = UUID.randomUUID();
        when(repository.findTaskFacts(taskId)).thenReturn(Optional.of(taskFact(taskId, "other-initiator")));

        assertThatThrownBy(() -> service.details("initiator-a", false, taskId.toString()))
                .isInstanceOfSatisfying(TaskQueryException.class, e -> {
                    assertThat(e.status()).isEqualTo(404);
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                });

        TaskDetails details = service.details("manager-a", true, taskId.toString());
        assertThat(details.businessTaskId()).isEqualTo(taskId);
        assertThat(details.initiatorLogin()).isEqualTo("other-initiator");

        when(repository.findTaskFacts(any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.details("manager-a", true, taskId.toString()))
                .isInstanceOfSatisfying(TaskQueryException.class,
                        e -> assertThat(e.status()).isEqualTo(404));
    }

    @Test
    @DisplayName("S06-WP06-01-18: невалидный UUID задания отклоняется 400 с fieldError id до обращения к БД")
    void malformedTaskIdIsRejectedBeforeRepositoryAccess() {
        assertThatThrownBy(() -> service.details("initiator-a", false, "not-a-uuid"))
                .isInstanceOfSatisfying(TaskQueryException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(e.fieldErrors()).anySatisfy(
                            error -> assertThat(error.field()).isEqualTo("id"));
                });
        assertThatThrownBy(() -> service.history("initiator-a", false, "not-a-uuid", Map.of()))
                .isInstanceOfSatisfying(TaskQueryException.class,
                        e -> assertThat(e.status()).isEqualTo(400));
        verify(repository, never()).findTaskFacts(any());
        verify(repository, never()).history(any(), any(Boolean.class), any(Boolean.class), any(Integer.class),
                any(Integer.class));
    }

    private TaskListCriteria captureCriteria() {
        ArgumentCaptor<TaskListCriteria> captor = ArgumentCaptor.forClass(TaskListCriteria.class);
        verify(repository, org.mockito.Mockito.atLeastOnce()).list(captor.capture());
        List<TaskListCriteria> all = captor.getAllValues();
        return all.get(all.size() - 1);
    }

    private void assertValidationError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
                                       String... expectedFields) {
        assertThatThrownBy(call).isInstanceOfSatisfying(TaskQueryException.class, e -> {
            assertThat(e.status()).isEqualTo(400);
            assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_ERROR);
            for (String field : expectedFields) {
                assertThat(e.fieldErrors()).anySatisfy(
                        error -> assertThat(error.field()).isEqualTo(field));
            }
        });
    }

    private TaskFactRow taskFact(UUID taskId, String initiatorLogin) {
        return new TaskFactRow(taskId, "Задание", "Описание",
                OffsetDateTime.of(2026, 12, 8, 9, 0, 0, 0, ZoneOffset.UTC),
                null, null, UUID.randomUUID(), initiatorLogin,
                "PENDING_SEND", null, null, null, null,
                null, null, null, "SENDING");
    }
}
