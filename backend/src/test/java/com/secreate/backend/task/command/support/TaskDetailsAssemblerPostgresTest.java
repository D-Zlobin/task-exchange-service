package com.secreate.backend.task.command.support;

import com.secreate.backend.task.command.TaskCommandPostgresTestBase;
import com.secreate.backend.task.command.api.TaskCommandResult;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.command.domain.TaskCommandService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TaskDetailsAssemblerPostgresTest extends TaskCommandPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final TaskCommandService service = service(dataSource);

    @Test
    void lateSuccessAfterManualCloseProducesDoneAndKeepsFacts() {
        String login = "late-success-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, login);
        String key = UUID.randomUUID().toString();
        TaskCreateRequest request = request("Поздний результат", "Проверка статуса повторного ответа");
        TaskCommandResult created = service.createOrReplay(login, key, request);
        UUID taskId = created.details().businessTaskId();
        assertThat(created.details().userStatus()).isEqualTo(TaskDetails.UserStatus.SENDING);

        Long resultId = jdbc.queryForObject("""
                INSERT INTO received_results (
                    result_id, business_task_id, operation_id, result_origin, external_seq,
                    outcome, payload, error_message, occurred_at, received_at, source)
                VALUES (?, ?, NULL, 'CORRECTED', 1, 'SUCCESS', '{"ok":true}'::jsonb,
                        NULL, now(), now(), 'CALLBACK')
                RETURNING id
                """, Long.class, UUID.randomUUID(), taskId);
        jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?", resultId, taskId);
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'MANUALLY_CLOSED', next_attempt_at = NULL "
                + "WHERE business_task_id = ?", taskId);
        jdbc.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at) "
                + "VALUES (?, 'Ручное закрытие', 'ручное закрытие', ?, now())", taskId, initiatorId);

        TaskDetails replayed = service.createOrReplay(login, key, request).details();

        assertThat(replayed.userStatus()).isEqualTo(TaskDetails.UserStatus.DONE);
        assertThat(replayed.acceptance().confirmed()).isFalse();
        assertThat(replayed.actualResult().outcome()).isEqualTo(TaskDetails.ActualResult.ActualOutcome.SUCCESS);
        assertThat(replayed.actualResult().payload().get("ok").asBoolean()).isTrue();
        assertThat(replayed.manualClose()).isNotNull();
        assertThat(replayed.manualClose().reason()).isEqualTo("Ручное закрытие");
    }
}
