package com.secreate.backend.integration.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Timestamp;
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
 * Сквозные проверки API сверки WP-03-09 в полном контексте приложения:
 * POST /api/operator/reconciliation/run и GET /api/operator/reconciliation/runs
 * по матрице ролей контракта (запуск — только оператор, чтение — оператор и
 * руководитель), пагинация и whitelist-сортировка журнала, безопасный FAILED
 * при недоступном эмуляторе и реальное восстановление результата ручным
 * запуском через HTTP к подменному эмулятору. Планировщики доставки и сверки
 * заглушены длинным initial-delay: запуски выполняются только через API.
 */
@SpringBootTest(properties = {
        "secreate.reconciliation.service-token=test-wave3c-api-token",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-initial-delay=PT10M"
})
@AutoConfigureMockMvc
class ReconciliationApiTest {

    private static final String RUN_PATH = "/api/operator/reconciliation/run";
    private static final String RUNS_PATH = "/api/operator/reconciliation/runs";
    private static final String SESSION_COOKIE = "SECREATE_SESSION";

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();
    private static final FakeReconciliationServer EMULATOR = FakeReconciliationServer.start();
    private static final ObjectMapper JSON = new ObjectMapper();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        return container;
    }

    @DynamicPropertySource
    static void applicationProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("secreate.reconciliation.emulator-base-url", EMULATOR::baseUrl);
    }

    @AfterAll
    static void stopEmulator() {
        EMULATOR.close();
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void operatorManualRunRecoversMissingResultOverHttp() throws Exception {
        UUID initiatorId = insertUser("api-recon-" + UUID.randomUUID());
        UUID taskId = insertTask(initiatorId, "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        EMULATOR.respondWithJournal(FakeReconciliationServer.journal(
                new FakeReconciliationServer.JournalItem(1,
                        "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + taskId + "\","
                                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                                + "\"outcome\":\"SUCCESS\",\"payload\":{\"sum\":42},"
                                + "\"occurredAt\":\"2026-12-01T10:00:00Z\",\"sequence\":1}")));

        String operator = login("operator", "operator-password");
        MvcResult result = mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(operator)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.runId").isString())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.cursor").value("1"))
                .andExpect(jsonPath("$.fetchedResults").value(1))
                .andExpect(jsonPath("$.startedAt").isString())
                .andExpect(jsonPath("$.finishedAt").isString())
                .andExpect(jsonPath("$.discrepancies[0].type").value("MISSING_INBOUND_RESULT"))
                .andExpect(jsonPath("$.discrepancies[0].businessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.discrepancies[0].resultId").value(resultId.toString()))
                .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        UUID runId = UUID.fromString(body.get("runId").asText());

        // Сервисный токен ушёл эмулятору; результат сохранён каналом сверки с runId.
        assertThat(EMULATOR.lastRequest().serviceToken()).isEqualTo("test-wave3c-api-token");
        List<String> sources = jdbc.queryForList(
                "SELECT source FROM received_results WHERE business_task_id = ?", String.class, taskId);
        assertThat(sources).containsExactly("RECONCILIATION");
        UUID storedRun = jdbc.queryForObject(
                "SELECT reconciliation_run_id FROM received_results WHERE business_task_id = ?",
                UUID.class, taskId);
        assertThat(storedRun).isEqualTo(runId);
        String queueState = jdbc.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?", String.class, taskId);
        assertThat(queueState).isEqualTo("PROCESSING_COMPLETED");
        String mode = jdbc.queryForObject(
                "SELECT mode FROM reconciliation_runs WHERE run_id = ?", String.class, runId);
        assertThat(mode).isEqualTo("MANUAL");
        UUID runOperator = jdbc.queryForObject(
                "SELECT operator_id FROM reconciliation_runs WHERE run_id = ?", UUID.class, runId);
        UUID seededOperator = jdbc.queryForObject(
                "SELECT id FROM users WHERE login = 'operator'", UUID.class);
        assertThat(runOperator).isEqualTo(seededOperator);
    }

    @Test
    void manualRunAndRunsHistoryRespectRoleMatrix() throws Exception {
        EMULATOR.respondWithJournal(List.of());
        String initiator = login("initiator", "initiator-password");
        String operator = login("operator", "operator-password");
        String manager = login("manager", "manager-password");

        // Запуск — только оператор.
        mockMvc.perform(post(RUN_PATH)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(initiator))).andExpect(status().isForbidden());
        mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(manager))).andExpect(status().isForbidden());
        mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(operator))).andExpect(status().isAccepted());

        // Чтение журнала — оператор и руководитель; инициатору и анониму отказ.
        mockMvc.perform(get(RUNS_PATH)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(RUNS_PATH).cookie(sessionCookie(initiator))).andExpect(status().isForbidden());
        mockMvc.perform(get(RUNS_PATH).cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray());
        mockMvc.perform(get(RUNS_PATH).cookie(sessionCookie(manager)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").isNumber())
                .andExpect(jsonPath("$.totalPages").isNumber())
                .andExpect(jsonPath("$.content[0].runId").isString())
                .andExpect(jsonPath("$.content[0].cursor").isString())
                .andExpect(jsonPath("$.content[0].status").isString())
                .andExpect(jsonPath("$.content[0].fetchedResults").isNumber());
    }

    @Test
    void runsHistorySupportsPaginationAndWhitelistedSort() throws Exception {
        EMULATOR.respondWithJournal(List.of());
        String operator = login("operator", "operator-password");

        UUID older = runAndReturnId(operator);
        Thread.sleep(20);
        UUID newer = runAndReturnId(operator);

        MvcResult descResult = mockMvc.perform(get(RUNS_PATH)
                        .param("size", "100").param("sort", "startedAt,desc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andReturn();
        List<String> descOrder = runIds(descResult);
        assertThat(descOrder).contains(older.toString(), newer.toString());
        assertThat(descOrder.indexOf(newer.toString())).isLessThan(descOrder.indexOf(older.toString()));

        MvcResult ascResult = mockMvc.perform(get(RUNS_PATH)
                        .param("size", "100").param("sort", "startedAt,asc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andReturn();
        List<String> ascOrder = runIds(ascResult);
        assertThat(ascOrder.indexOf(older.toString())).isLessThan(ascOrder.indexOf(newer.toString()));

        // Пагинация: страница из одного элемента согласована с totalPages.
        mockMvc.perform(get(RUNS_PATH).param("size", "1").param("page", "0").cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalPages").value(
                        org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        // Нарушения параметров — 400 VALIDATION_ERROR с указанием поля.
        assertValidationError(operator, "page", "-1", "page");
        assertValidationError(operator, "size", "0", "size");
        assertValidationError(operator, "size", "101", "size");
        assertValidationError(operator, "sort", "unknownField,desc", "sort");
        assertValidationError(operator, "sort", "startedAt;sideways", "sort");
    }

    @Test
    void failedRunIsReturnedAndListedWithoutSecrets() throws Exception {
        EMULATOR.failWith(503, "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\"}");
        String operator = login("operator", "operator-password");

        MvcResult result = mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(operator)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("errorMessage", "Exception", "stackTrace", "test-wave3c-api-token");
        UUID runId = UUID.fromString(JSON.readTree(body).get("runId").asText());

        String dbStatus = jdbc.queryForObject(
                "SELECT status FROM reconciliation_runs WHERE run_id = ?", String.class, runId);
        assertThat(dbStatus).isEqualTo("FAILED");
        String errorMessage = jdbc.queryForObject(
                "SELECT error_message FROM reconciliation_runs WHERE run_id = ?", String.class, runId);
        assertThat(errorMessage).contains("503").doesNotContain("test-wave3c-api-token");
        Long newCursor = jdbc.queryForObject(
                "SELECT new_cursor FROM reconciliation_runs WHERE run_id = ?", Long.class, runId);
        assertThat(newCursor).isNull();

        mockMvc.perform(get(RUNS_PATH).cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.runId == '" + runId + "')].status")
                        .value(org.hamcrest.Matchers.hasItem("FAILED")));
    }

    private UUID runAndReturnId(String operatorToken) throws Exception {
        MvcResult result = mockMvc.perform(post(RUN_PATH).cookie(sessionCookie(operatorToken)))
                .andExpect(status().isAccepted())
                .andReturn();
        return UUID.fromString(JSON.readTree(result.getResponse().getContentAsString())
                .get("runId").asText());
    }

    private List<String> runIds(MvcResult result) throws Exception {
        JsonNode content = JSON.readTree(result.getResponse().getContentAsString()).get("content");
        List<String> ids = new java.util.ArrayList<>();
        content.forEach(node -> ids.add(node.get("runId").asText()));
        return ids;
    }

    private void assertValidationError(String operatorToken, String param, String value, String field)
            throws Exception {
        mockMvc.perform(get(RUNS_PATH).param(param, value).cookie(sessionCookie(operatorToken)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value(field));
    }

    private String login(String login, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String setCookie = result.getResponse().getHeader("Set-Cookie");
        if (setCookie == null) {
            throw new IllegalStateException("Set-Cookie отсутствует после входа");
        }
        return setCookie.split(";", 2)[0].substring((SESSION_COOKIE + "=").length());
    }

    private Cookie sessionCookie(String token) {
        return new Cookie(SESSION_COOKIE, token);
    }

    private UUID insertUser(String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', ?, true, ?)",
                id, login, "Тестовый инициатор " + login,
                Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    private UUID insertTask(UUID initiatorId, String exchangeState) {
        UUID businessTaskId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, 'Задание API сверки', 'Описание', ?)",
                businessTaskId, initiatorId, Timestamp.from(now.toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, ?, NULL, 1, ?)",
                businessTaskId, exchangeState, Timestamp.from(now.toInstant()));
        return businessTaskId;
    }
}
