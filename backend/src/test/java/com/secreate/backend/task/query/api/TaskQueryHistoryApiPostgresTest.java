package com.secreate.backend.task.query.api;

import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.query.TaskQueryPostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/tasks/{id}/history против реального PostgreSQL: инициатор получает
 * пользовательскую историю без внутренних прав ручного повтора и технических
 * сбоев очереди, руководитель — полную значимую историю, порядок стабилен по
 * (occurredAt, id), пагинация точная, чужое задание не раскрывается.
 */
class TaskQueryHistoryApiPostgresTest extends TaskQueryPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final TaskCommandService commandService = commandService(dataSource);

    private MockMvc mvc;
    private String initiatorALogin;
    private String initiatorBLogin;
    private String managerLogin;
    private String operatorLogin;
    private UUID initiatorAId;
    private UUID initiatorBId;
    private UUID managerId;
    private UUID operatorId;

    @BeforeEach
    void setUp() {
        mvc = queryMvc(queryService(dataSource));
        initiatorALogin = "init-a-" + UUID.randomUUID();
        initiatorBLogin = "init-b-" + UUID.randomUUID();
        managerLogin = "manager-" + UUID.randomUUID();
        operatorLogin = "operator-" + UUID.randomUUID();
        initiatorAId = insertUser(jdbc, initiatorALogin, Role.INITIATOR);
        initiatorBId = insertUser(jdbc, initiatorBLogin, Role.INITIATOR);
        managerId = insertUser(jdbc, managerLogin, Role.MANAGER);
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
    }

    @Test
    void initiatorHistoryHidesInternalRetryAndTechnicalFailures() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Задание с богатой историей", "описание");
        OffsetDateTime base = utcNow();
        UUID firstOperation = insertDeliveryOperation(jdbc, taskId, 1, base.plus(1, ChronoUnit.MINUTES));
        insertHistoryEvent(jdbc, taskId, "OPERATION_SENT", base.plus(1, ChronoUnit.MINUTES), null, "SYSTEM",
                null, firstOperation, null, null);
        insertHistoryEvent(jdbc, taskId, "ACCEPTED", base.plus(2, ChronoUnit.MINUTES), null, "SYSTEM",
                null, firstOperation, null, null);
        insertHistoryEvent(jdbc, taskId, "TEMPORARY_FAILURE", base.plus(3, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, null, null);
        insertHistoryEvent(jdbc, taskId, "RETRY_REQUESTED", base.plus(4, ChronoUnit.MINUTES), operatorId, "USER",
                null, null, null, null);
        insertHistoryEvent(jdbc, taskId, "PERMANENT_FAILURE", base.plus(5, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, null, null);
        long successResult = receiveResult(jdbc, taskId, "SUCCESS", "{\"ok\":true}", null,
                base.plus(6, ChronoUnit.MINUTES));
        insertHistoryEvent(jdbc, taskId, "RESULT_RECEIVED", base.plus(6, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, successResult, null);
        insertHistoryEvent(jdbc, taskId, "ERROR_RESOLVED", base.plus(7, ChronoUnit.MINUTES), operatorId, "USER",
                null, null, null, null);

        MvcResult response = mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(4))
                .andReturn();

        String body = response.getResponse().getContentAsString();
        // только пользовательская проекция: создание, приём, ошибка содержимого, результат
        assertThat(body).contains("TASK_CREATED", "ACCEPTANCE_CONFIRMED", "CONTENT_ERROR", "RESULT_RECEIVED");
        assertThat(body).doesNotContain("MANUAL_RETRY", "TEMPORARY_FAILURE", "OPERATION_SENT",
                "QUEUED", "ERROR_RESOLVED", "RETRY_REQUESTED", "PERMANENT_FAILURE");
        // технические идентификаторы retry/сбоев и внутренние детали не раскрываются
        assertThat(body).doesNotContain("stackTrace", "\"detail\"");

        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(5))
                .andExpect(jsonPath("$.content[*].type").value(org.hamcrest.Matchers.hasItem("MANUAL_RETRY")));
    }

    @Test
    void failureResultProjectsToExecutionErrorWithUserMessage() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Задание с ошибкой исполнения", "описание");
        OffsetDateTime base = utcNow();
        long failureResult = receiveResult(jdbc, taskId, "FAILURE", null,
                "Внешняя система не смогла выполнить задание", base.plus(1, ChronoUnit.MINUTES));
        insertHistoryEvent(jdbc, taskId, "RESULT_RECEIVED", base.plus(1, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, failureResult, null);

        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[0].type").value("EXECUTION_ERROR"))
                .andExpect(jsonPath("$.content[0].message").value("Внешняя система не смогла выполнить задание"))
                .andExpect(jsonPath("$.content[0].resultId").isString());
    }

    @Test
    void correctedCopyHistoryReferencesOriginTask() throws Exception {
        UUID origin = createTask(commandService, initiatorALogin, "Исходное задание", "с постоянной ошибкой");
        setQueueState(jdbc, origin, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        UUID copy = createCorrectedCopy(commandService, initiatorALogin, "Исправленная копия", "исправлено", origin);

        mvc.perform(get("/api/tasks/{id}/history", copy)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("CORRECTED_COPY_CREATED"))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(origin.toString()))
                .andExpect(jsonPath("$.content[0].author").value(initiatorALogin));
    }

    @Test
    void orderIsStableByOccurredAtAndIdWithPagination() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Задание с равными временами", "описание");
        OffsetDateTime sameTime = utcNow().plus(1, ChronoUnit.MINUTES);
        insertHistoryEvent(jdbc, taskId, "ACCEPTED", sameTime, null, "SYSTEM", null, null, null, null);
        insertHistoryEvent(jdbc, taskId, "PERMANENT_FAILURE", sameTime, null, "SYSTEM", null, null, null, null);
        insertManualClose(jdbc, taskId, operatorId, "закрыто", utcNow().plus(2, ChronoUnit.MINUTES));
        insertHistoryEvent(jdbc, taskId, "MANUALLY_CLOSED", utcNow().plus(2, ChronoUnit.MINUTES),
                operatorId, "USER", "закрыто", null, null, null);

        // desc: равные occurredAt упорядочены по id убыванию — PERMANENT_FAILURE вставлен после ACCEPTED
        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(4))
                .andExpect(jsonPath("$.content[0].type").value("MANUAL_CLOSE"))
                .andExpect(jsonPath("$.content[0].reason").value("закрыто"))
                .andExpect(jsonPath("$.content[1].type").value("CONTENT_ERROR"))
                .andExpect(jsonPath("$.content[2].type").value("ACCEPTANCE_CONFIRMED"))
                .andExpect(jsonPath("$.content[3].type").value("TASK_CREATED"));

        // asc переворачивает порядок
        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .param("sort", "createdAt,asc")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("TASK_CREATED"))
                .andExpect(jsonPath("$.content[3].type").value("MANUAL_CLOSE"));

        // пагинация точная
        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .param("size", "3").param("page", "1")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(3))
                .andExpect(jsonPath("$.totalElements").value(4))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].type").value("TASK_CREATED"));
    }

    @Test
    void systemActorShownAsSystemAndUserActorAsLogin() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Авторы событий", "описание");
        insertHistoryEvent(jdbc, taskId, "ACCEPTED", utcNow().plus(1, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, null, null);

        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("ACCEPTANCE_CONFIRMED"))
                .andExpect(jsonPath("$.content[0].author").value("SYSTEM"))
                .andExpect(jsonPath("$.content[1].type").value("TASK_CREATED"))
                .andExpect(jsonPath("$.content[1].author").value(initiatorALogin));
    }

    @Test
    void foreignOrUnknownTaskHistoryIsNotRevealed() throws Exception {
        UUID foreign = createTask(commandService, initiatorBLogin, "Чужое задание", "чужая история");
        insertHistoryEvent(jdbc, foreign, "ACCEPTED", utcNow().plus(1, ChronoUnit.MINUTES), null, "SYSTEM",
                null, null, null, null);

        mvc.perform(get("/api/tasks/{id}/history", foreign)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/tasks/{id}/history", UUID.randomUUID())
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/tasks/{id}/history", "bad-uuid")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void invalidPaginationAndSortReturn400() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Проверка параметров", "описание");

        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .param("size", "0")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));

        mvc.perform(get("/api/tasks/{id}/history", taskId)
                        .param("sort", "occurredAt,asc")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
    }
}
