package com.secreate.backend.regression.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S06-WP06-02-06…09 — канал результатов и актуальный фактический успех через
 * полный стек: callback с сервисным токеном по HTTP, инициаторская карточка,
 * отчёт, CSV и dashboard обязаны согласованно отражать последний полученный
 * результат независимо от occurred_at; дубли не дают побочных эффектов;
 * поздний результат после ручного закрытия учитывается при сохранении закрытия
 * (доменные правила п.9–10, п.40, п.44, п.52, п.58; П05.4–6, П11.2–5,
 * П12.2–4).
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
class CallbackReportConsistencyRegressionTest extends RegressionApiTestBase {

    private OffsetDateTime occurredAt(long minutes) {
        return OffsetDateTime.ofInstant(java.time.Instant.now(), ZoneOffset.UTC).minusMinutes(minutes);
    }

    @Test
    void s06Wp060206_actualSuccessIsVisibleConsistentlyAcrossDetailsReportCsvAndDashboard() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String manager = login("manager", "manager-password");
        UUID taskId = createTask(initiator, "Нормальный успех", "s06-success-" + UUID.randomUUID());
        UUID operationId = UUID.randomUUID();

        callback(successResultMessage(UUID.randomUUID(), taskId, operationId, 1, occurredAt(2)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.receivedAt").exists());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("PROCESSING_COMPLETED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT outcome FROM received_results WHERE business_task_id = ?", String.class, taskId))
                .isEqualTo("SUCCESS");

        // Инициатор: зелёный статус приёма не нужен — фактический успех сам даёт «Выполнено».
        JsonNode details = initiatorTask(initiator, taskId);
        assertThat(details.get("userStatus").asText()).isEqualTo("DONE");
        assertThat(details.get("actualResult").get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(details.get("actualResult").get("payload").get("marker").asText()).isEqualTo("s06-wp06-02");

        // Отчёт фактически успешных содержит задание; CSV согласован с JSON.
        JsonNode report = managerReport(manager);
        assertThat(report.get("totalElements").asLong()).isEqualTo(1);
        JsonNode item = report.get("content").get(0);
        assertThat(item.get("businessTaskId").asText()).isEqualTo(taskId.toString());
        assertThat(item.get("manualClosePreceded").asBoolean()).isFalse();
        String csv = mockMvc.perform(get("/api/reports/executions.csv").cookie(session(manager)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(csv).contains(taskId.toString()).contains("Нормальный успех");

        // Dashboard считает тот же актуальный фактический успех.
        JsonNode dashboard = managerDashboard(manager);
        assertThat(dashboard.get("totalTasks").asLong()).isEqualTo(1);
        assertThat(dashboard.get("succeededTasks").asLong()).isEqualTo(1);
        assertThat(dashboard.get("pendingTasks").asLong()).isZero();
        assertThat(dashboard.get("manuallyClosedTasks").asLong()).isZero();
        assertThat(dashboard.get("executionErrorTasks").asLong()).isZero();
    }

    @Test
    void s06Wp060207_lateFailureReplacesActualSuccessRegardlessOfOccurredAt() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String manager = login("manager", "manager-password");
        String operator = login("operator", "operator-password");
        UUID taskId = createTask(initiator, "Поздняя ошибка", "s06-late-failure-" + UUID.randomUUID());
        UUID operationId = UUID.randomUUID();

        callback(successResultMessage(UUID.randomUUID(), taskId, operationId, 1, occurredAt(10)))
                .andExpect(status().isAccepted());
        assertThat(managerReport(manager).get("totalElements").asLong()).isEqualTo(1);

        // Пока актуальный факт — успех, ручной повтор запрещён.
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId),
                        "s06-late-retry-denied-" + UUID.randomUUID())
                        .cookie(session(operator)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        // Поздний результат с более ранним occurredAt всё равно становится актуальным.
        callback(failureResultMessage(UUID.randomUUID(), taskId, operationId, 2, occurredAt(30),
                        "Внешнее исполнение завершилось ошибкой"))
                .andExpect(status().isAccepted());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, taskId))
                .isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT lr.outcome FROM tasks t JOIN received_results lr ON lr.id = t.latest_received_result_id"
                        + " WHERE t.business_task_id = ?", String.class, taskId)).isEqualTo("FAILURE");

        // Отчёт и dashboard немедленно отражают новый актуальный факт.
        assertThat(managerReport(manager).get("totalElements").asLong()).isZero();
        JsonNode dashboard = managerDashboard(manager);
        assertThat(dashboard.get("succeededTasks").asLong()).isZero();
        assertThat(dashboard.get("executionErrorTasks").asLong()).isEqualTo(1);

        // Показанное «Выполнено» не откатывается — но здесь приёма не было, поэтому
        // зелёный статус и не показывался: поздняя ошибка исполнения его не создаёт.
        String detailsBody = mockMvc.perform(get("/api/tasks/{id}", taskId).cookie(session(initiator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("SENDING"))
                .andExpect(jsonPath("$.actualResult.outcome").value("FAILURE"))
                .andReturn().getResponse().getContentAsString();
        assertThat(detailsBody).doesNotContain("Exception", "stackTrace", operationId.toString());

        // Ограничения действий пересчитаны по актуальному состоянию: retry и close снова разрешены.
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/retry", taskId),
                        "s06-late-retry-allowed-" + UUID.randomUUID())
                        .cookie(session(operator)))
                .andExpect(status().isOk());
        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/manual-close", taskId),
                        "s06-late-close-" + UUID.randomUUID())
                        .cookie(session(operator))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Ошибка исполнения зафиксирована\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("MANUALLY_CLOSED"));
    }

    @Test
    void s06Wp060208_duplicateCallbackIsJournaledWithoutUncontrolledSideEffects() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String manager = login("manager", "manager-password");
        UUID taskId = createTask(initiator, "Дубли результата", "s06-dup-result-" + UUID.randomUUID());
        String message = successResultMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, occurredAt(1));

        callback(message).andExpect(status().isAccepted());
        callback(message).andExpect(status().isAccepted());

        // Журнал получений хронологичен и не дедуплируется: обе записи видны в порядке получения
        // (receive_sequence — глобальный монотонный номер канала получения).
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, taskId))
                .isEqualTo(2);
        List<Long> sequences = jdbcTemplate.queryForList(
                "SELECT receive_sequence FROM received_results WHERE business_task_id = ?"
                        + " ORDER BY receive_sequence", Long.class, taskId);
        assertThat(sequences).hasSize(2);
        assertThat(sequences.get(1)).isGreaterThan(sequences.get(0));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'RESULT_RECEIVED'",
                Long.class, taskId)).isEqualTo(2);
        // Контролируемые эффекты: актуальный факт и учётные реестры не разъезжаются.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT lr.outcome FROM tasks t JOIN received_results lr ON lr.id = t.latest_received_result_id"
                        + " WHERE t.business_task_id = ?", String.class, taskId)).isEqualTo("SUCCESS");
        assertThat(managerReport(manager).get("totalElements").asLong()).isEqualTo(1);
        assertThat(managerDashboard(manager).get("succeededTasks").asLong()).isEqualTo(1);
    }

    @Test
    void s06Wp060209_lateSuccessAfterManualCloseIsIncludedInReportWithClosurePreserved() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String manager = login("manager", "manager-password");
        String operator = login("operator", "operator-password");
        UUID taskId = createTask(initiator, "Успех после закрытия", "s06-late-success-" + UUID.randomUUID());

        mockMvc.perform(withKey(post("/api/operator/tasks/{id}/manual-close", taskId),
                        "s06-late-close-key-" + UUID.randomUUID())
                        .cookie(session(operator))
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Результат не требуется для учёта\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("MANUALLY_CLOSED"));

        callback(successResultMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1, occurredAt(1)))
                .andExpect(status().isAccepted());

        // Поздний успех принят: фактическое состояние успешно, закрытие сохранено в истории.
        JsonNode report = managerReport(manager);
        assertThat(report.get("totalElements").asLong()).isEqualTo(1);
        JsonNode item = report.get("content").get(0);
        assertThat(item.get("businessTaskId").asText()).isEqualTo(taskId.toString());
        assertThat(item.get("manualClosePreceded").asBoolean()).isTrue();
        assertThat(item.get("manualCloseReason").asText()).isEqualTo("Результат не требуется для учёта");

        JsonNode dashboard = managerDashboard(manager);
        assertThat(dashboard.get("succeededTasks").asLong()).isEqualTo(1);
        assertThat(dashboard.get("manuallyClosedTasks").asLong()).isEqualTo(1);

        // История содержит оба события в порядке получения и не переписывает прошлое.
        List<Long> ordered = jdbcTemplate.query(
                "SELECT id FROM task_history WHERE business_task_id = ? AND event_type IN"
                        + " ('MANUALLY_CLOSED', 'RESULT_RECEIVED') ORDER BY id",
                (rs, rowNum) -> rs.getLong("id"), taskId);
        assertThat(ordered).hasSize(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT event_type FROM task_history WHERE business_task_id = ? AND id = ?",
                String.class, taskId, ordered.get(0))).isEqualTo("MANUALLY_CLOSED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("MANUALLY_CLOSED");
    }
}
