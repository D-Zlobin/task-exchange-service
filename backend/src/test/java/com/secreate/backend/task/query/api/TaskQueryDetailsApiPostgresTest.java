package com.secreate.backend.task.query.api;

import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.query.TaskQueryPostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/tasks/{id} против реального PostgreSQL: раздельные блоки приёма,
 * требуемого действия и фактического результата; зелёное «Выполнено» после
 * приёма не откатывается; постоянная ошибка содержимого требует исправленную
 * копию поверх DONE; успешный результат без приёма даёт DONE; ручное закрытие
 * без приёма и результата — CLOSED_BY_OPERATOR; чужое задание не раскрывается.
 */
class TaskQueryDetailsApiPostgresTest extends TaskQueryPostgresTestBase {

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
    void initialStateIsSendingAndNeverShownAsSuccess() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Новое задание", "только что создано");

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.title").value("Новое задание"))
                .andExpect(jsonPath("$.description").value("только что создано"))
                .andExpect(jsonPath("$.initiatorLogin").value(initiatorALogin))
                .andExpect(jsonPath("$.userStatus").value("SENDING"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(false))
                .andExpect(jsonPath("$.acceptance.confirmedAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.requiredAction.type").value("NONE"))
                .andExpect(jsonPath("$.actualResult.outcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.actualResult.payload").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.actualResult.userMessage").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.manualClose").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.exchangeState").doesNotExist())
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void acceptanceGivesDoneAndIsNotRolledBackByLaterFailureResult() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Принятое задание", "приём подтверждён");
        confirmAcceptance(jdbc, taskId, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, taskId, "PENDING_RESULT", null);
        receiveResult(jdbc, taskId, "FAILURE", null, "Внешнее исполнение завершилось ошибкой",
                utcNow().plus(2, ChronoUnit.MINUTES));

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("DONE"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(true))
                .andExpect(jsonPath("$.acceptance.confirmedAt").isString())
                .andExpect(jsonPath("$.requiredAction.type").value("NONE"))
                .andExpect(jsonPath("$.actualResult.outcome").value("FAILURE"))
                .andExpect(jsonPath("$.actualResult.userMessage").value("Внешнее исполнение завершилось ошибкой"))
                .andExpect(jsonPath("$.actualResult.payload").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void permanentContentErrorOverAcceptedDoneKeepsDoneButRequiresCopy() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Принятое с ошибкой", "конфликт состояний");
        confirmAcceptance(jdbc, taskId, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, taskId, "ACTION_REQUIRED", "PERMANENT_CONTENT");

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("DONE"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(true))
                .andExpect(jsonPath("$.requiredAction.type").value("CORRECTED_COPY_REQUIRED"))
                .andExpect(jsonPath("$.requiredAction.message").isString());
    }

    @Test
    void permanentContentErrorBeforeAcceptanceShowsActionRequired() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Отклонённое содержимое", "невалидно");
        setQueueState(jdbc, taskId, "ACTION_REQUIRED", "PERMANENT_CONTENT");

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("ACTION_REQUIRED"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(false))
                .andExpect(jsonPath("$.requiredAction.type").value("CORRECTED_COPY_REQUIRED"))
                .andExpect(jsonPath("$.actualResult.outcome").value("NOT_CONFIRMED"));
    }

    @Test
    void successfulResultWithoutAcceptanceAlsoGivesDone() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Успех без подтверждения приёма",
                "ответ о приёме потерян");
        receiveResult(jdbc, taskId, "SUCCESS", "{\"report\":\"готово\"}", null,
                utcNow().plus(2, ChronoUnit.MINUTES));

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("DONE"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(false))
                .andExpect(jsonPath("$.requiredAction.type").value("NONE"))
                .andExpect(jsonPath("$.actualResult.outcome").value("SUCCESS"))
                .andExpect(jsonPath("$.actualResult.payload.report").value("готово"));
    }

    @Test
    void manualCloseWithoutAcceptanceAndResultShowsClosedByOperator() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Закрыто оператором", "без результата");
        insertManualClose(jdbc, taskId, operatorId, "Дубликат заявки", utcNow().plus(3, ChronoUnit.MINUTES));

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("CLOSED_BY_OPERATOR"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(false))
                .andExpect(jsonPath("$.actualResult.outcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.manualClose.closedBy").value(operatorLogin))
                .andExpect(jsonPath("$.manualClose.reason").value("Дубликат заявки"))
                .andExpect(jsonPath("$.manualClose.closedAt").isString());
    }

    @Test
    void lateSuccessResultAfterManualCloseUpdatesOutcomeButCloseStays() throws Exception {
        UUID taskId = createTask(commandService, initiatorALogin, "Поздний успех", "после закрытия");
        insertManualClose(jdbc, taskId, operatorId, "Закрыто до результата", utcNow().plus(3, ChronoUnit.MINUTES));
        receiveResult(jdbc, taskId, "SUCCESS", "{\"late\":true}", null,
                utcNow().plus(4, ChronoUnit.MINUTES));

        mvc.perform(get("/api/tasks/{id}", taskId)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userStatus").value("DONE"))
                .andExpect(jsonPath("$.actualResult.outcome").value("SUCCESS"))
                .andExpect(jsonPath("$.actualResult.payload.late").value(true))
                .andExpect(jsonPath("$.manualClose.reason").value("Закрыто до результата"));
    }

    @Test
    void correctedCopyCardReferencesOrigin() throws Exception {
        UUID origin = createTask(commandService, initiatorALogin, "Исходное задание", "с постоянной ошибкой");
        setQueueState(jdbc, origin, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        UUID copy = createCorrectedCopy(commandService, initiatorALogin, "Исправленная копия", "исправлено", origin);

        mvc.perform(get("/api/tasks/{id}", copy)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.correctedFromTaskId").value(origin.toString()))
                .andExpect(jsonPath("$.userStatus").value("SENDING"));
    }

    @Test
    void initiatorGets404ForForeignOrUnknownTask() throws Exception {
        UUID foreign = createTask(commandService, initiatorBLogin, "Чужое задание", "чужое описание");
        UUID nonexistent = UUID.randomUUID();

        mvc.perform(get("/api/tasks/{id}", foreign)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.stackTrace").doesNotExist());

        mvc.perform(get("/api/tasks/{id}", nonexistent)
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/tasks/{id}", "not-a-uuid")
                        .principal(principal(initiatorAId, initiatorALogin, Role.INITIATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));
    }

    @Test
    void managerReadsAnyTaskWithoutSecrets() throws Exception {
        UUID foreign = createTask(commandService, initiatorBLogin, "Задание инициатора B", "описание B");
        confirmAcceptance(jdbc, foreign, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, foreign, "PENDING_RESULT", null);

        mvc.perform(get("/api/tasks/{id}", foreign)
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(foreign.toString()))
                .andExpect(jsonPath("$.initiatorLogin").value(initiatorBLogin))
                .andExpect(jsonPath("$.userStatus").value("DONE"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(true));

        mvc.perform(get("/api/tasks/{id}", UUID.randomUUID())
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isNotFound());
    }
}
