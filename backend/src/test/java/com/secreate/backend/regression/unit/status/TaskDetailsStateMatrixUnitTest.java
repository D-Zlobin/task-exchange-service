package com.secreate.backend.regression.unit.status;

import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Модульная матрица раздельных состояний карточки задания (WP-06-01,
 * docs/spec/02-domain-rules.md §"Раздельные состояния"): состояние для
 * инициатора вычисляется из сохранённых фактов (приём, постоянная ошибка
 * содержимого, актуальный результат, ручное закрытие), а не хранится отдельно.
 * Записи БД подменяются моком JdbcTemplate, поэтому проверки чистые и быстрые.
 */
class TaskDetailsStateMatrixUnitTest {

    private static final OffsetDateTime CREATED_AT =
            OffsetDateTime.of(2026, 12, 8, 9, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime ACCEPTED_AT =
            OffsetDateTime.of(2026, 12, 8, 9, 5, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime CLOSED_AT =
            OffsetDateTime.of(2026, 12, 8, 9, 30, 0, 0, ZoneOffset.UTC);

    /** Сохранённые факты задания: приём, состояние очереди, ручное закрытие, актуальный результат. */
    private record Facts(OffsetDateTime acceptedAt, String exchangeState, String lastErrorClass,
                         String closeReason, String closeByLogin, OffsetDateTime closedAt,
                         Long latestResultId, String resultOutcome, String resultPayloadJson,
                         String resultErrorMessage, UUID originTaskId) {

        static Facts sending() {
            return new Facts(null, "PENDING_SEND", null, null, null, null,
                    null, null, null, null, null);
        }

        Facts accepted() {
            return new Facts(ACCEPTED_AT, exchangeState, lastErrorClass, closeReason, closeByLogin,
                    closedAt, latestResultId, resultOutcome, resultPayloadJson, resultErrorMessage, originTaskId);
        }

        Facts permanentlyRejected() {
            return new Facts(acceptedAt, "ACTION_REQUIRED", "PERMANENT_CONTENT", closeReason, closeByLogin,
                    closedAt, latestResultId, resultOutcome, resultPayloadJson, resultErrorMessage, originTaskId);
        }

        Facts succeeded(String payloadJson) {
            return new Facts(acceptedAt, exchangeState, lastErrorClass, closeReason, closeByLogin,
                    closedAt, 77L, "SUCCESS", payloadJson, null, originTaskId);
        }

        Facts failed(String errorMessage) {
            return new Facts(acceptedAt, exchangeState, lastErrorClass, closeReason, closeByLogin,
                    closedAt, 77L, "FAILURE", null, errorMessage, originTaskId);
        }

        Facts manuallyClosed() {
            return new Facts(acceptedAt, "MANUALLY_CLOSED", lastErrorClass,
                    "Считать выполненным", "operator-a", CLOSED_AT,
                    latestResultId, resultOutcome, resultPayloadJson, resultErrorMessage, originTaskId);
        }
    }

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final TaskDetailsAssembler assembler = new TaskDetailsAssembler(jdbc);

    private TaskDetails assemble(UUID taskId, Facts facts) {
        stubTaskRow(taskId, facts);
        stubQueueRow(taskId, facts);
        stubManualCloseRow(taskId, facts);
        stubResultRow(facts);
        return assembler.assemble(taskId);
    }

    @Test
    @DisplayName("S06-WP06-01-05: без приёма, результата и закрытия задание «Отправляется»")
    void plainQueuedTaskIsSendingWithoutGreenMark() {
        TaskDetails details = assemble(UUID.randomUUID(), Facts.sending());

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.acceptance().confirmedAt()).isNull();
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED);
        assertThat(details.manualClose()).isNull();
        assertThat(details.requiredAction().type())
                .isEqualTo(TaskDetails.RequiredAction.RequiredActionType.NONE);
    }

    @Test
    @DisplayName("S06-WP06-01-06: подтверждённый приём не откатывается постоянной ошибкой содержимого")
    void acceptedStatusSurvivesPermanentRejectionWithCopyBlock() {
        TaskDetails details = assemble(UUID.randomUUID(), Facts.sending().accepted().permanentlyRejected());

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(details.acceptance().confirmed()).isTrue();
        assertThat(details.acceptance().confirmedAt()).isEqualTo(ACCEPTED_AT);
        assertThat(details.requiredAction().type())
                .isEqualTo(TaskDetails.RequiredAction.RequiredActionType.CORRECTED_COPY_REQUIRED);
        assertThat(details.requiredAction().message())
                .contains("Требуется исправленная копия");
    }

    @Test
    @DisplayName("S06-WP06-01-07: постоянная ошибка до приёма требует действия инициатора")
    void permanentRejectionBeforeAcceptanceRequiresAction() {
        TaskDetails details = assemble(UUID.randomUUID(), Facts.sending().permanentlyRejected());

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.ACTION_REQUIRED);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.requiredAction().type())
                .isEqualTo(TaskDetails.RequiredAction.RequiredActionType.CORRECTED_COPY_REQUIRED);
    }

    @Test
    @DisplayName("S06-WP06-01-08: актуальный успех без подтверждения приёма даёт «Выполнено» с содержимым")
    void actualSuccessWithoutAcceptanceYieldsDoneWithPayload() {
        TaskDetails details = assemble(UUID.randomUUID(),
                Facts.sending().succeeded("{\"report\":\"готово\"}"));

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.SUCCESS);
        assertThat(details.actualResult().payload().get("report").asText()).isEqualTo("готово");
        assertThat(details.actualResult().userMessage()).isNull();
    }

    @Test
    @DisplayName("S06-WP06-01-09: ошибка исполнения показывается понятным сообщением без содержимого")
    void actualFailureExposesUserMessageOnly() {
        TaskDetails details = assemble(UUID.randomUUID(), Facts.sending().failed("Внешнее исполнение не завершилось"));

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.FAILURE);
        assertThat(details.actualResult().payload()).isNull();
        assertThat(details.actualResult().userMessage()).isEqualTo("Внешнее исполнение не завершилось");
    }

    @Test
    @DisplayName("S06-WP06-01-10: ручное закрытие без приёма и результата — «Закрыто оператором» без зелёной отметки")
    void manualCloseWithoutAcceptanceShowsClosedByOperator() {
        TaskDetails details = assemble(UUID.randomUUID(), Facts.sending().manuallyClosed());

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.CLOSED_BY_OPERATOR);
        assertThat(details.acceptance().confirmed()).isFalse();
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED);
        assertThat(details.manualClose()).isNotNull();
        assertThat(details.manualClose().reason()).isEqualTo("Считать выполненным");
        assertThat(details.manualClose().closedBy()).isEqualTo("operator-a");
        assertThat(details.manualClose().closedAt()).isEqualTo(CLOSED_AT);
    }

    @Test
    @DisplayName("S06-WP06-01-11: поздний успех после ручного закрытия меняет исход и сохраняет закрытие")
    void lateSuccessAfterManualCloseTurnsDoneAndKeepsClosure() {
        TaskDetails details = assemble(UUID.randomUUID(),
                Facts.sending().manuallyClosed().succeeded("{\"ok\":true}"));

        assertThat(details.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(details.actualResult().outcome())
                .isEqualTo(TaskDetails.ActualResult.ActualOutcome.SUCCESS);
        assertThat(details.actualResult().payload().get("ok").asBoolean()).isTrue();
        assertThat(details.manualClose()).isNotNull();
        assertThat(details.manualClose().reason()).isEqualTo("Считать выполненным");
    }

    private void stubTaskRow(UUID taskId, Facts facts) {
        when(jdbc.queryForObject(contains("FROM tasks t JOIN users u"), any(RowMapper.class), eq(taskId)))
                .thenAnswer(invocation -> {
                    RowMapper<?> rowMapper = invocation.getArgument(1, RowMapper.class);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getObject("business_task_id", UUID.class)).thenReturn(taskId);
                    when(rs.getString("title")).thenReturn("Задание");
                    when(rs.getString("description")).thenReturn("Описание");
                    when(rs.getObject("created_at", OffsetDateTime.class)).thenReturn(CREATED_AT);
                    when(rs.getObject("origin_business_task_id", UUID.class)).thenReturn(facts.originTaskId());
                    when(rs.getObject("accepted_at", OffsetDateTime.class)).thenReturn(facts.acceptedAt());
                    when(rs.getObject("latest_received_result_id")).thenReturn(facts.latestResultId());
                    when(rs.getString("initiator_login")).thenReturn("initiator-a");
                    return rowMapper.mapRow(rs, 1);
                });
    }

    private void stubQueueRow(UUID taskId, Facts facts) {
        when(jdbc.query(contains("FROM delivery_queue"), any(ResultSetExtractor.class), eq(taskId)))
                .thenAnswer(invocation -> {
                    ResultSetExtractor<?> extractor = invocation.getArgument(1, ResultSetExtractor.class);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.next()).thenReturn(true);
                    when(rs.getString("exchange_state")).thenReturn(facts.exchangeState());
                    when(rs.getString("last_error_class")).thenReturn(facts.lastErrorClass());
                    return extractor.extractData(rs);
                });
    }

    private void stubManualCloseRow(UUID taskId, Facts facts) {
        when(jdbc.query(contains("FROM manual_closures"), any(ResultSetExtractor.class), eq(taskId)))
                .thenAnswer(invocation -> {
                    ResultSetExtractor<?> extractor = invocation.getArgument(1, ResultSetExtractor.class);
                    ResultSet rs = mock(ResultSet.class);
                    if (facts.closeReason() == null) {
                        when(rs.next()).thenReturn(false);
                    } else {
                        when(rs.next()).thenReturn(true);
                        when(rs.getString("reason")).thenReturn(facts.closeReason());
                        when(rs.getObject("closed_at", OffsetDateTime.class)).thenReturn(facts.closedAt());
                        when(rs.getString("closed_by_login")).thenReturn(facts.closeByLogin());
                    }
                    return extractor.extractData(rs);
                });
    }

    private void stubResultRow(Facts facts) {
        if (facts.latestResultId() == null) {
            return;
        }
        when(jdbc.query(contains("FROM received_results"), any(ResultSetExtractor.class),
                eq(facts.latestResultId())))
                .thenAnswer(invocation -> {
                    ResultSetExtractor<?> extractor = invocation.getArgument(1, ResultSetExtractor.class);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.next()).thenReturn(true);
                    when(rs.getString("outcome")).thenReturn(facts.resultOutcome());
                    when(rs.getString("payload_json")).thenReturn(facts.resultPayloadJson());
                    when(rs.getString("error_message")).thenReturn(facts.resultErrorMessage());
                    return extractor.extractData(rs);
                });
    }
}
