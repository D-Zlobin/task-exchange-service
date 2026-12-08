package com.secreate.backend.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.backend.security.Role;
import com.secreate.backend.task.query.api.TaskPage;
import com.secreate.backend.task.query.domain.TaskQueryService;
import com.secreate.backend.task.query.persistence.TaskQueryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/dashboard против реального PostgreSQL: счётчики соответствуют
 * общему реестру руководителя (те же projections состояний очереди и
 * актуального результата), ручное закрытие считается по сохранённым
 * manual_closures независимо от позднего успеха, актуальный успех/ошибка
 * следуют за указателем tasks.latest_received_result_id. Контейнер общий для
 * класса, поэтому проверки сравнивают дельты от снимка до фикстуры — очистка
 * между методами и между прогонами не требуется.
 */
class DashboardApiPostgresTest extends DashboardPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private DashboardService service;
    private TaskQueryService registry;
    private UUID initiatorId;
    private UUID otherInitiatorId;
    private UUID operatorId;
    private String managerLogin;
    private UUID managerId;

    @BeforeEach
    void setUp() {
        service = dashboardService(dataSource, jdbcActualSuccessQuery(jdbc));
        mvc = dashboardMvc(service);
        registry = new TaskQueryService(new TaskQueryRepository(jdbc));
        initiatorId = insertUser(jdbc, "init-a-" + UUID.randomUUID(), Role.INITIATOR);
        otherInitiatorId = insertUser(jdbc, "init-b-" + UUID.randomUUID(), Role.INITIATOR);
        operatorId = insertUser(jdbc, "operator-" + UUID.randomUUID(), Role.OPERATOR);
        managerLogin = "manager-" + UUID.randomUUID();
        managerId = insertUser(jdbc, managerLogin, Role.MANAGER);
    }

    @Test
    void countersMatchRegistryAndSavedFacts() throws Exception {
        Dashboard before = service.getDashboard();
        Map<String, Long> registryBefore = registrySnapshot();

        // Ожидание: задания в трёх состояниях очереди (PENDING_SEND,
        // PENDING_RETRY, PENDING_RESULT); четвёртое ожидающее — ниже, с
        // актуальной ошибкой исполнения в PENDING_RESULT.
        insertTask(jdbc, initiatorId, "Ожидает отправки", "pending send");
        UUID pendingRetry = insertTask(jdbc, initiatorId, "Ожидает повтора", "pending retry");
        setQueueState(jdbc, pendingRetry, "PENDING_RETRY", "TEMPORARY");
        UUID pendingResult = insertTask(jdbc, otherInitiatorId, "Ожидает результата", "pending result");
        setQueueState(jdbc, pendingResult, "PENDING_RESULT", null);
        // Требует действия: постоянная ошибка содержимого.
        UUID actionRequired = insertTask(jdbc, otherInitiatorId, "Требует действия", "permanent content");
        setQueueState(jdbc, actionRequired, "ACTION_REQUIRED", "PERMANENT_CONTENT");
        // Закрыто оператором без результата.
        UUID closed = insertTask(jdbc, initiatorId, "Закрыто оператором", "manual close");
        setQueueState(jdbc, closed, "MANUALLY_CLOSED", null);
        insertManualClose(jdbc, closed, operatorId, "Неактуально", utcNow());
        // Фактический успех после подтверждённого приёма.
        UUID succeeded = insertTask(jdbc, initiatorId, "Успешное", "accepted and succeeded");
        confirmAcceptance(jdbc, succeeded, utcNow().plus(1, ChronoUnit.MINUTES));
        setQueueState(jdbc, succeeded, "PROCESSING_COMPLETED", null);
        receiveResult(jdbc, succeeded, "SUCCESS", "{\"answer\": 42}", null,
                utcNow().plus(2, ChronoUnit.MINUTES));
        // Ошибка исполнения: актуальный результат FAILURE; запись очереди при
        // этом остаётся в PENDING_RESULT и тоже входит в ожидающие.
        UUID failed = insertTask(jdbc, otherInitiatorId, "Ошибка исполнения", "failure result");
        setQueueState(jdbc, failed, "PENDING_RESULT", null);
        receiveResult(jdbc, failed, "FAILURE", null, "Внешнее исполнение завершилось ошибкой",
                utcNow().plus(1, ChronoUnit.MINUTES));
        // Поздний успех после ручного закрытия: учитывается в обеих категориях.
        UUID closedThenSucceeded = insertTask(jdbc, initiatorId, "Закрыто, затем успех", "late success");
        setQueueState(jdbc, closedThenSucceeded, "MANUALLY_CLOSED", null);
        insertManualClose(jdbc, closedThenSucceeded, operatorId, "Закрыто до результата",
                utcNow().plus(1, ChronoUnit.MINUTES));
        receiveResult(jdbc, closedThenSucceeded, "SUCCESS", "{\"late\": true}", null,
                utcNow().plus(2, ChronoUnit.MINUTES));

        mvc.perform(get("/api/dashboard").principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalTasks").value((int) (before.totalTasks() + 8)))
                .andExpect(jsonPath("$.pendingTasks").value((int) (before.pendingTasks() + 4)))
                .andExpect(jsonPath("$.actionRequiredTasks").value((int) (before.actionRequiredTasks() + 1)))
                .andExpect(jsonPath("$.manuallyClosedTasks").value((int) (before.manuallyClosedTasks() + 2)))
                .andExpect(jsonPath("$.succeededTasks").value((int) (before.succeededTasks() + 2)))
                .andExpect(jsonPath("$.executionErrorTasks").value((int) (before.executionErrorTasks() + 1)));

        // Сверка с общим реестром руководителя: те же projections состояний.
        Map<String, Long> registryAfter = registrySnapshot();
        assertThat(registryAfter.get("total")).isEqualTo(registryBefore.get("total") + 8);
        assertThat(registryAfter.get("exchangeState:PENDING_SEND"))
                .isEqualTo(registryBefore.get("exchangeState:PENDING_SEND") + 1);
        assertThat(registryAfter.get("exchangeState:PENDING_RETRY"))
                .isEqualTo(registryBefore.get("exchangeState:PENDING_RETRY") + 1);
        assertThat(registryAfter.get("exchangeState:PENDING_RESULT"))
                .isEqualTo(registryBefore.get("exchangeState:PENDING_RESULT") + 2);
        assertThat(registryAfter.get("exchangeState:ACTION_REQUIRED"))
                .isEqualTo(registryBefore.get("exchangeState:ACTION_REQUIRED") + 1);
        assertThat(registryAfter.get("exchangeState:MANUALLY_CLOSED"))
                .isEqualTo(registryBefore.get("exchangeState:MANUALLY_CLOSED") + 2);
        assertThat(registryAfter.get("exchangeState:PROCESSING_COMPLETED"))
                .isEqualTo(registryBefore.get("exchangeState:PROCESSING_COMPLETED") + 1);
        // Актуальный результат реестра совпадает с показателями панели.
        assertThat(registryAfter.get("actualOutcome:SUCCESS"))
                .isEqualTo(registryBefore.get("actualOutcome:SUCCESS") + 2);
        assertThat(registryAfter.get("actualOutcome:FAILURE"))
                .isEqualTo(registryBefore.get("actualOutcome:FAILURE") + 1);
        // Пользовательский статус CLOSED_BY_OPERATOR не включает поздний успех,
        // а счётчик панели идёт по сохранённым manual_closures.
        assertThat(registryAfter.get("status:CLOSED_BY_OPERATOR"))
                .isEqualTo(registryBefore.get("status:CLOSED_BY_OPERATOR") + 1);
    }

    @Test
    void actualOutcomeSwitchMovesTaskBetweenSuccessAndError() throws Exception {
        Dashboard before = service.getDashboard();

        UUID taskId = insertTask(jdbc, initiatorId, "Меняющийся результат", "outcome switch");
        setQueueState(jdbc, taskId, "PENDING_RESULT", null);
        receiveResult(jdbc, taskId, "FAILURE", null, "Первая ошибка исполнения", utcNow());

        Dashboard afterFailure = service.getDashboard();
        assertThat(afterFailure.executionErrorTasks()).isEqualTo(before.executionErrorTasks() + 1);
        assertThat(afterFailure.succeededTasks()).isEqualTo(before.succeededTasks());

        // Новый актуальный успех заменяет ошибку.
        receiveResult(jdbc, taskId, "SUCCESS", "{\"fixed\": true}", null, utcNow().plus(1, ChronoUnit.MINUTES));
        Dashboard afterSuccess = service.getDashboard();
        assertThat(afterSuccess.executionErrorTasks()).isEqualTo(before.executionErrorTasks());
        assertThat(afterSuccess.succeededTasks()).isEqualTo(before.succeededTasks() + 1);

        // Актуальная ошибка после прежнего успеха исключает задание из успешных.
        receiveResult(jdbc, taskId, "FAILURE", null, "Повторная ошибка исполнения",
                utcNow().plus(2, ChronoUnit.MINUTES));
        Dashboard afterSecondFailure = service.getDashboard();
        assertThat(afterSecondFailure.succeededTasks()).isEqualTo(before.succeededTasks());
        assertThat(afterSecondFailure.executionErrorTasks()).isEqualTo(before.executionErrorTasks() + 1);

        // И снова успех возвращает задание в успешные.
        receiveResult(jdbc, taskId, "SUCCESS", "{\"fixedAgain\": true}", null,
                utcNow().plus(3, ChronoUnit.MINUTES));
        Dashboard afterSecondSuccess = service.getDashboard();
        assertThat(afterSecondSuccess.succeededTasks()).isEqualTo(before.succeededTasks() + 1);
        assertThat(afterSecondSuccess.executionErrorTasks()).isEqualTo(before.executionErrorTasks());

        // Реестр руководителя видит ту же актуальную картину.
        assertThat(registryTotal(Map.of("actualOutcome", "SUCCESS")))
                .isEqualTo(afterSecondSuccess.succeededTasks());
        assertThat(registryTotal(Map.of("actualOutcome", "FAILURE")))
                .isEqualTo(afterSecondSuccess.executionErrorTasks());
    }

    @Test
    void dashboardExposesOnlyContractFields() throws Exception {
        String body = mvc.perform(get("/api/dashboard")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "totalTasks", "pendingTasks", "actionRequiredTasks",
                "manuallyClosedTasks", "succeededTasks", "executionErrorTasks");
        assertThat(body).doesNotContain("password", "token", "secret", "stackTrace", "Exception");
    }

    @Test
    void missingActualSuccessQueryGivesExplicitErrorInsteadOfFabricatedZero() throws Exception {
        MockMvc brokenMvc = dashboardMvc(
                new DashboardService(new DashboardRepository(jdbc), providerOf(null)));

        String body = brokenMvc.perform(get("/api/dashboard")
                        .principal(principal(managerId, managerLogin, Role.MANAGER)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("succeededTasks");
    }

    @Test
    void requestWithoutSessionIsRejected() throws Exception {
        mvc.perform(get("/api/dashboard"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    private long registryTotal(Map<String, String> filters) {
        Map<String, String> params = new HashMap<>(filters);
        params.put("size", "1");
        TaskPage page = registry.list(managerLogin, true, params);
        return page.totalElements();
    }

    /** Снимок счётчиков общего реестра руководителя по фильтрам сверки. */
    private Map<String, Long> registrySnapshot() {
        Map<String, Long> snapshot = new HashMap<>();
        snapshot.put("total", registryTotal(Map.of()));
        for (String state : new String[]{"PENDING_SEND", "PENDING_RETRY", "PENDING_RESULT",
                "ACTION_REQUIRED", "MANUALLY_CLOSED", "PROCESSING_COMPLETED"}) {
            snapshot.put("exchangeState:" + state, registryTotal(Map.of("exchangeState", state)));
        }
        snapshot.put("actualOutcome:SUCCESS", registryTotal(Map.of("actualOutcome", "SUCCESS")));
        snapshot.put("actualOutcome:FAILURE", registryTotal(Map.of("actualOutcome", "FAILURE")));
        snapshot.put("status:CLOSED_BY_OPERATOR", registryTotal(Map.of("status", "CLOSED_BY_OPERATOR")));
        return snapshot;
    }
}
