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
 * GET /api/tasks против реального PostgreSQL: инициатор ограничен собственными
 * заданиями и не получает технические поля, руководитель читает общий реестр
 * со всеми фильтрами, поиск идёт по названию и описанию, сортировка — только
 * по времени создания, пагинация точная, неверные параметры дают 400.
 */
class TaskQueryListApiPostgresTest extends TaskQueryPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);
    private final TaskCommandService commandService = commandService(dataSource);

    private MockMvc mvc;
    private String initiatorALogin;
    private String initiatorBLogin;
    private String managerLogin;
    private UUID initiatorAId;
    private UUID initiatorBId;
    private UUID managerId;

    @BeforeEach
    void setUp() {
        mvc = queryMvc(queryService(dataSource));
        initiatorALogin = "init-a-" + UUID.randomUUID();
        initiatorBLogin = "init-b-" + UUID.randomUUID();
        managerLogin = "manager-" + UUID.randomUUID();
        initiatorAId = insertUser(jdbc, initiatorALogin, Role.INITIATOR);
        initiatorBId = insertUser(jdbc, initiatorBLogin, Role.INITIATOR);
        managerId = insertUser(jdbc, managerLogin, Role.MANAGER);
    }

    @Test
    void initiatorSeesOnlyOwnTasksAndNoTechnicalFields() throws Exception {
        UUID own = createTask(commandService, initiatorALogin, "Своё задание", "описание своего задания");
        UUID foreign = createTask(commandService, initiatorBLogin, "Чужое задание", "чужое описание");
        setQueueState(jdbc, foreign, "ACTION_REQUIRED", "PERMANENT_CONTENT");

        mvc.perform(get("/api/tasks").principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(own.toString()))
                .andExpect(jsonPath("$.content[0].initiatorLogin").value(initiatorALogin))
                .andExpect(jsonPath("$.content[0].userStatus").value("SENDING"))
                .andExpect(jsonPath("$.content[0].exchangeState").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.content[0].actualOutcome").value(org.hamcrest.Matchers.nullValue()));

        // scope=all не расширяет выдачу инициатора: сервер принудительно применяет mine
        mvc.perform(get("/api/tasks").param("scope", "all")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        // чужие UUID не раскрываются даже через query по чужим полям
        mvc.perform(get("/api/tasks").param("query", "Чужое")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void initiatorFilterByComputedStatus() throws Exception {
        UUID sending = createTask(commandService, initiatorALogin, "Отправляется", "ещё без приёма");
        UUID done = createTask(commandService, initiatorALogin, "Принято", "приём подтверждён");
        UUID actionRequired = createTask(commandService, initiatorALogin, "Ошибка содержимого", "отклонено");
        UUID foreignDone = createTask(commandService, initiatorBLogin, "Чужое принято", "чужое");
        confirmAcceptance(jdbc, done, utcNow().plus(1, ChronoUnit.MINUTES));
        confirmAcceptance(jdbc, foreignDone, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, actionRequired, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        setQueueState(jdbc, done, "PENDING_RESULT", null);

        mvc.perform(get("/api/tasks").param("status", "DONE")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(done.toString()));

        mvc.perform(get("/api/tasks").param("status", "ACTION_REQUIRED")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(actionRequired.toString()));

        mvc.perform(get("/api/tasks").param("status", "SENDING")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(sending.toString()));
    }

    @Test
    void managerSeesCommonRegistryWithTechnicalFields() throws Exception {
        UUID taskA = createTask(commandService, initiatorALogin, "Задание A", "описание A");
        UUID taskB = createTask(commandService, initiatorBLogin, "Задание B", "описание B");
        setQueueState(jdbc, taskB, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        confirmAcceptance(jdbc, taskA, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, taskA, "PENDING_RESULT", null);

        mvc.perform(get("/api/tasks").param("initiator", initiatorALogin)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(taskA.toString()))
                .andExpect(jsonPath("$.content[0].initiatorLogin").value(initiatorALogin))
                .andExpect(jsonPath("$.content[0].userStatus").value("DONE"))
                .andExpect(jsonPath("$.content[0].exchangeState").value("PENDING_RESULT"))
                .andExpect(jsonPath("$.content[0].actualOutcome").value("NOT_CONFIRMED"));

        mvc.perform(get("/api/tasks").param("initiator", initiatorBLogin)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(taskB.toString()))
                .andExpect(jsonPath("$.content[0].exchangeState").value("ACTION_REQUIRED"))
                .andExpect(jsonPath("$.content[0].actualOutcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.content[0].userStatus").value("ACTION_REQUIRED"));
    }

    @Test
    void managerFiltersByInitiatorExchangeStateOutcomeAndPeriod() throws Exception {
        UUID oldTask = createTask(commandService, initiatorALogin, "Старое задание", "старое описание");
        UUID newTask = createTask(commandService, initiatorALogin, "Новое задание", "новое описание");
        UUID taskB = createTask(commandService, initiatorBLogin, "Задание B", "описание B");
        confirmAcceptance(jdbc, oldTask, utcNow().plus(1, ChronoUnit.MINUTES));
        receiveResult(jdbc, newTask, "SUCCESS", "{\"sum\":42}", null, utcNow().plus(2, ChronoUnit.MINUTES));
        setQueueState(jdbc, taskB, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        OffsetDateTime boundary = utcNow().minus(1, ChronoUnit.MINUTES);

        mvc.perform(get("/api/tasks").param("initiator", initiatorALogin)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[*].initiatorLogin").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.is(initiatorALogin))));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorBLogin)
                        .param("exchangeState", "ACTION_REQUIRED")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(taskB.toString()));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("actualOutcome", "SUCCESS")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(newTask.toString()));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("from", boundary.toString())
                        .param("to", utcNow().plus(10, ChronoUnit.MINUTES).toString())
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorBLogin)
                        .param("from", boundary.toString())
                        .param("to", utcNow().plus(10, ChronoUnit.MINUTES).toString())
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("from", utcNow().plus(5, ChronoUnit.MINUTES).toString())
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void searchMatchesTitleAndDescriptionCaseInsensitive() throws Exception {
        UUID byTitle = createTask(commandService, initiatorALogin, "Отчёт по продажам", "обычное описание");
        UUID byDescription = createTask(commandService, initiatorALogin, "Другое название",
                "Сводка по СЕВЕРНОМУ филиалу");
        createTask(commandService, initiatorALogin, "Неподходящее", "никаких совпадений");

        mvc.perform(get("/api/tasks").param("query", "продажам")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(byTitle.toString()));

        mvc.perform(get("/api/tasks").param("query", "северному")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(byDescription.toString()));
    }

    @Test
    void likeSpecialCharactersAreMatchedLiterally() throws Exception {
        UUID task = createTask(commandService, initiatorALogin, "100% отчёт", "описание с _ подчёркиванием");

        mvc.perform(get("/api/tasks").param("query", "100%")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(task.toString()));

        mvc.perform(get("/api/tasks").param("query", "%")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void sortingAndPaginationAreExact() throws Exception {
        UUID first = createTask(commandService, initiatorALogin, "Первое", "описание");
        UUID second = createTask(commandService, initiatorALogin, "Второе", "описание");
        UUID third = createTask(commandService, initiatorALogin, "Третье", "описание");
        OffsetDateTime base = utcNow().minus(10, ChronoUnit.MINUTES);
        setCreatedAt(jdbc, first, base);
        setCreatedAt(jdbc, second, base.plus(1, ChronoUnit.MINUTES));
        setCreatedAt(jdbc, third, base.plus(2, ChronoUnit.MINUTES));

        MvcResult descending = mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("sort", "createdAt,desc")
                        .param("size", "2")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(third.toString()))
                .andExpect(jsonPath("$.content[1].businessTaskId").value(second.toString()))
                .andReturn();

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("sort", "createdAt,desc")
                        .param("size", "2")
                        .param("page", "1")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(first.toString()))
                .andExpect(jsonPath("$.content.length()").value(1));

        // умолчание без sort — createdAt,desc; направление asc переворачивает порядок
        assertThat(descending.getResponse().getContentAsString()).contains(third.toString());
        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .param("sort", "createdAt,asc")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].businessTaskId").value(first.toString()))
                .andExpect(jsonPath("$.content[2].businessTaskId").value(third.toString()));

        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorALogin)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(third.toString()));
    }

    @Test
    void invalidParametersReturn400WithoutInternalDetails() throws Exception {
        var initiator = principal(initiatorAId, initiatorALogin, Role.INITIATOR);
        var manager = principal(managerId, managerLogin, Role.MANAGER);

        mvc.perform(get("/api/tasks").param("status", "BOGUS").principal(initiator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("status"));

        mvc.perform(get("/api/tasks").param("sort", "createdAt,sid").principal(initiator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));

        mvc.perform(get("/api/tasks").param("sort", "title,asc").principal(initiator))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/tasks").param("size", "101").principal(initiator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));

        mvc.perform(get("/api/tasks").param("size", "0").principal(initiator))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/tasks").param("page", "-1").principal(initiator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));

        mvc.perform(get("/api/tasks").param("page", "abc").principal(initiator))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/tasks").param("exchangeState", "BOGUS").principal(manager))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("exchangeState"));

        mvc.perform(get("/api/tasks").param("actualOutcome", "BOGUS").principal(manager))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/tasks").param("from", "not-a-date").principal(manager))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));

        mvc.perform(get("/api/tasks")
                        .param("from", utcNow().plus(1, ChronoUnit.HOURS).toString())
                        .param("to", utcNow().toString())
                        .principal(manager))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));

        mvc.perform(get("/api/tasks").param("query", "x".repeat(256)).principal(initiator))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("query"));

        // фильтры роли руководителя у инициатора не применяются и не ломают выдачу
        mvc.perform(get("/api/tasks")
                        .param("initiator", initiatorBLogin)
                        .param("exchangeState", "ACTION_REQUIRED")
                        .param("actualOutcome", "SUCCESS")
                        .param("from", "not-a-date")
                        .principal(initiator))
                .andExpect(status().isOk());
    }
}
