package com.secreate.backend.externalservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозные проверки read-only прокси WP-04-09 в полном контексте приложения:
 * все семь GET /api/external-service/** выполняют реальные HTTP-вызовы к
 * подменному эмулятору (/external-api/**) с сервисным токеном и возвращают
 * проекции без изменений; документированные фильтры/пагинация/сортировка
 * пробрасываются; роли OPERATOR и MANAGER читают, INITIATOR, аноним и
 * сервисный токен без сессии отклоняются; изменяющие методы запрещены и
 * никогда не доходят до эмулятора; управляющий /management/api/ не
 * проксируется; сбой эмулятора даёт явную 502 EXTERNAL_READ_ERROR с временем
 * последней успешной попытки вместо пустого журнала или устаревших данных.
 * Планировщики доставки и сверки заглушены длинным initial-delay, чтобы
 * журнал захваченных запросов содержал только вызовы прокси.
 */
@SpringBootTest(properties = {
        "secreate.externalservice.service-token=test-wave4b-proxy-token",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-initial-delay=PT10M"
})
@AutoConfigureMockMvc
class ExternalServiceProxyApiTest {

    private static final String BASE = "/api/external-service";
    private static final String SESSION_COOKIE = "SECREATE_SESSION";
    private static final String SERVICE_TOKEN = "test-wave4b-proxy-token";
    private static final String TASK_ID = "11111111-2222-3333-4444-555555555555";

    private static final String STATE_BODY = "{\"activeScenario\":\"NORMAL\",\"tasksReceived\":3,"
            + "\"operationsReceived\":5,\"executionsCompleted\":2,\"resultsPendingDelivery\":1}";
    private static final String TASKS_BODY = "{\"content\":[{\"businessTaskId\":\"" + TASK_ID + "\","
            + "\"title\":\"External task\",\"createdAt\":\"2026-12-01T10:00:00Z\","
            + "\"status\":\"EXECUTION_SUCCEEDED\",\"operationsTotal\":2,\"executionsTotal\":1}],"
            + "\"page\":0,\"size\":20,\"totalElements\":1,\"totalPages\":1}";
    private static final String TASK_DETAIL_BODY = "{\"businessTaskId\":\"" + TASK_ID + "\","
            + "\"title\":\"External task\",\"description\":\"Payload\",\"createdAt\":\"2026-12-01T10:00:00Z\","
            + "\"status\":\"EXECUTION_SUCCEEDED\",\"operationsTotal\":2,\"executionsTotal\":1,"
            + "\"execution\":{\"executionId\":7,\"outcome\":\"SUCCESS\",\"occurredAt\":\"2026-12-01T10:00:05Z\"}}";
    private static final String OPERATIONS_BODY = "{\"content\":[{\"operationId\":\"" + UUID.randomUUID() + "\","
            + "\"businessTaskId\":\"" + TASK_ID + "\",\"receivedAt\":\"2026-12-01T10:00:01Z\","
            + "\"correlationId\":\"" + UUID.randomUUID() + "\",\"outcome\":\"ACCEPTED\","
            + "\"rejectionReason\":null}],\"page\":0,\"size\":20,\"totalElements\":1,\"totalPages\":1}";
    private static final String EXECUTIONS_BODY = "{\"content\":[{\"executionId\":7,"
            + "\"businessTaskId\":\"" + TASK_ID + "\",\"outcome\":\"SUCCESS\","
            + "\"occurredAt\":\"2026-12-01T10:00:05Z\"}],\"page\":0,\"size\":20,"
            + "\"totalElements\":1,\"totalPages\":1}";
    private static final String RESULTS_BODY = "{\"content\":[{\"sequence\":11,"
            + "\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + TASK_ID + "\","
            + "\"originOperationId\":\"" + UUID.randomUUID() + "\",\"outcome\":\"SUCCESS\","
            + "\"source\":\"EXECUTION\",\"occurredAt\":\"2026-12-01T10:00:06Z\","
            + "\"delivery\":{\"status\":\"DELIVERED\",\"attempts\":1,"
            + "\"lastAttemptAt\":\"2026-12-01T10:00:07Z\",\"deliveredAt\":\"2026-12-01T10:00:07Z\"}}],"
            + "\"page\":0,\"size\":20,\"totalElements\":1,\"totalPages\":1}";
    private static final String AUDIT_BODY = "{\"content\":[{\"auditId\":3,\"actor\":\"owner\","
            + "\"actorKind\":\"USER\",\"action\":\"SCENARIO_CHANGED\",\"occurredAt\":\"2026-12-01T09:00:00Z\","
            + "\"activeScenario\":\"NORMAL\",\"details\":{\"preset\":\"NORMAL\"}}],"
            + "\"page\":0,\"size\":20,\"totalElements\":1,\"totalPages\":1}";
    private static final String EMPTY_PAGE_BODY = "{\"content\":[],\"page\":0,\"size\":20,"
            + "\"totalElements\":0,\"totalPages\":0}";

    /** Прокси-путь → ожидаемый путь эмулятора → эталонное тело проекции. */
    private static Map<String, String[]> resources() {
        Map<String, String[]> resources = new LinkedHashMap<>();
        resources.put(BASE + "/state", new String[]{"/external-api/state", STATE_BODY});
        resources.put(BASE + "/tasks", new String[]{"/external-api/tasks", TASKS_BODY});
        resources.put(BASE + "/tasks/" + TASK_ID, new String[]{"/external-api/tasks/" + TASK_ID, TASK_DETAIL_BODY});
        resources.put(BASE + "/operations", new String[]{"/external-api/operations", OPERATIONS_BODY});
        resources.put(BASE + "/executions", new String[]{"/external-api/executions", EXECUTIONS_BODY});
        resources.put(BASE + "/results", new String[]{"/external-api/results/journal", RESULTS_BODY});
        resources.put(BASE + "/audit", new String[]{"/external-api/audit", AUDIT_BODY});
        return resources;
    }

    private static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();
    private static final FakeExternalReadServer EMULATOR = FakeExternalReadServer.start();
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
        registry.add("secreate.externalservice.emulator-base-url", EMULATOR::baseUrl);
    }

    @AfterAll
    static void stopEmulator() {
        EMULATOR.close();
    }

    @Autowired
    MockMvc mockMvc;

    @BeforeEach
    void resetEmulator() {
        EMULATOR.reset();
    }

    @Test
    void operatorReadsAllResourcesThroughRealHttpWithoutModification() throws Exception {
        stubAllResources();
        String operator = login("operator", "operator-password");

        for (Map.Entry<String, String[]> resource : resources().entrySet()) {
            MvcResult result = mockMvc.perform(get(resource.getKey()).cookie(sessionCookie(operator)))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .as("проекция %s возвращается без изменений", resource.getKey())
                    .isEqualTo(resource.getValue()[1]);
        }

        for (String externalPath : resources().values().stream().map(paths -> paths[0]).toList()) {
            assertThat(EMULATOR.capturedFor(externalPath))
                    .as("реальный вызов %s", externalPath)
                    .hasSize(1);
        }
        assertThat(EMULATOR.requestCount()).isEqualTo(7);
        assertThat(EMULATOR.captured()).allSatisfy(request -> {
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.serviceToken()).isEqualTo(SERVICE_TOKEN);
            assertThat(request.path()).startsWith("/external-api/");
            assertThat(request.path()).doesNotStartWith("/management/");
        });
    }

    @Test
    void managerReadsAllResourcesThroughRealHttp() throws Exception {
        stubAllResources();
        String manager = login("manager", "manager-password");

        for (Map.Entry<String, String[]> resource : resources().entrySet()) {
            MvcResult result = mockMvc.perform(get(resource.getKey()).cookie(sessionCookie(manager)))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .isEqualTo(resource.getValue()[1]);
        }
        assertThat(EMULATOR.requestCount()).isEqualTo(7);
    }

    @Test
    void initiatorAnonymousAndBareServiceTokenAreDeniedWithoutProxying() throws Exception {
        stubAllResources();
        String initiator = login("initiator", "initiator-password");

        for (String path : resources().keySet()) {
            mockMvc.perform(get(path).cookie(sessionCookie(initiator)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
            mockMvc.perform(get(path))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
            // Сервисный токен сам по себе не даёт доступа к внутреннему прокси.
            mockMvc.perform(get(path).header("X-Service-Token", SERVICE_TOKEN))
                    .andExpect(status().isUnauthorized());
        }
        assertThat(EMULATOR.requestCount()).isZero();
    }

    @Test
    void modifyingMethodsAreDeniedAndNeverReachEmulator() throws Exception {
        stubAllResources();
        String operator = login("operator", "operator-password");
        String manager = login("manager", "manager-password");

        for (String path : resources().keySet()) {
            for (String token : new String[]{operator, manager}) {
                mockMvc.perform(post(path).cookie(sessionCookie(token))).andExpect(status().isForbidden());
                mockMvc.perform(put(path).cookie(sessionCookie(token))).andExpect(status().isForbidden());
                mockMvc.perform(patch(path).cookie(sessionCookie(token))).andExpect(status().isForbidden());
                mockMvc.perform(delete(path).cookie(sessionCookie(token))).andExpect(status().isForbidden());
            }
        }
        // Управляющие операции владельца не имеют прокси-эквивалента вовсе.
        for (String token : new String[]{operator, manager}) {
            mockMvc.perform(put(BASE + "/scenario").cookie(sessionCookie(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(BASE + "/tasks/" + TASK_ID + "/results").cookie(sessionCookie(token)))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post(BASE + "/results/release").cookie(sessionCookie(token)))
                    .andExpect(status().isForbidden());
        }
        assertThat(EMULATOR.requestCount()).isZero();
    }

    @Test
    void documentedFiltersPaginationAndSortAreForwarded() throws Exception {
        stubAllResources();
        String operator = login("operator", "operator-password");

        mockMvc.perform(get(BASE + "/tasks")
                        .param("query", "1111-2222").param("status", "EXECUTION_SUCCEEDED")
                        .param("page", "2").param("size", "5").param("sort", "createdAt,asc")
                        .param("unknownParam", "must-not-pass")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        Map<String, String> tasksQuery = EMULATOR.capturedFor("/external-api/tasks").get(0).query();
        assertThat(tasksQuery).containsExactlyInAnyOrderEntriesOf(Map.of(
                "query", "1111-2222", "status", "EXECUTION_SUCCEEDED",
                "page", "2", "size", "5", "sort", "createdAt,asc"));

        mockMvc.perform(get(BASE + "/operations")
                        .param("businessTaskId", TASK_ID).param("outcome", "ACCEPTED")
                        .param("page", "1").param("size", "10").param("sort", "receivedAt,asc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        assertThat(EMULATOR.capturedFor("/external-api/operations").get(0).query())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "businessTaskId", TASK_ID, "outcome", "ACCEPTED",
                        "page", "1", "size", "10", "sort", "receivedAt,asc"));

        mockMvc.perform(get(BASE + "/executions")
                        .param("businessTaskId", TASK_ID).param("outcome", "SUCCESS")
                        .param("page", "0").param("size", "20").param("sort", "occurredAt,asc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        assertThat(EMULATOR.capturedFor("/external-api/executions").get(0).query())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "businessTaskId", TASK_ID, "outcome", "SUCCESS",
                        "page", "0", "size", "20", "sort", "occurredAt,asc"));

        mockMvc.perform(get(BASE + "/results")
                        .param("businessTaskId", TASK_ID).param("outcome", "SUCCESS")
                        .param("source", "EXECUTION").param("deliveryStatus", "DELIVERED")
                        .param("page", "0").param("size", "20").param("sort", "sequence,asc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        assertThat(EMULATOR.capturedFor("/external-api/results/journal").get(0).query())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "businessTaskId", TASK_ID, "outcome", "SUCCESS", "source", "EXECUTION",
                        "deliveryStatus", "DELIVERED", "page", "0", "size", "20", "sort", "sequence,asc"));

        mockMvc.perform(get(BASE + "/audit")
                        .param("action", "SCENARIO_CHANGED")
                        .param("page", "0").param("size", "20").param("sort", "occurredAt,desc")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        assertThat(EMULATOR.capturedFor("/external-api/audit").get(0).query())
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "action", "SCENARIO_CHANGED", "page", "0", "size", "20", "sort", "occurredAt,desc"));

        // Без параметров прокси ничего не подставляет: значения по умолчанию применяет эмулятор.
        mockMvc.perform(get(BASE + "/tasks").cookie(sessionCookie(operator)))
                .andExpect(status().isOk());
        List<FakeExternalReadServer.CapturedRequest> defaultReads = EMULATOR.capturedFor("/external-api/tasks");
        assertThat(defaultReads.get(defaultReads.size() - 1).query()).isEmpty();
    }

    @Test
    void taskDetailNotFoundAndValidationErrorsAreTransparent() throws Exception {
        String operator = login("operator", "operator-password");
        UUID unknownId = UUID.randomUUID();
        String notFoundBody = "{\"status\":404,\"code\":\"NOT_FOUND\","
                + "\"message\":\"Внешнее задание не найдено\",\"path\":\"/external-api/tasks/" + unknownId + "\"}";
        EMULATOR.respond("/external-api/tasks/" + unknownId, 404, notFoundBody);
        String validationBody = "{\"status\":400,\"code\":\"VALIDATION_ERROR\","
                + "\"message\":\"Параметры запроса не прошли проверку\",\"path\":\"/external-api/tasks\","
                + "\"fieldErrors\":[{\"field\":\"size\",\"message\":\"Размер страницы должен быть от 1 до 100\"}]}";
        EMULATOR.respond("/external-api/tasks", request -> "0".equals(request.query().get("size"))
                ? new FakeExternalReadServer.Stub(400, validationBody)
                : new FakeExternalReadServer.Stub(200, TASKS_BODY));

        // Доменная 404 эмулятора доходит до оператора без изменений.
        MvcResult notFound = mockMvc.perform(get(BASE + "/tasks/" + unknownId).cookie(sessionCookie(operator)))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(notFound.getResponse().getContentAsString()).isEqualTo(notFoundBody);

        // Валидация параметров остаётся на стороне эмулятора, её 400 прозрачна.
        MvcResult validation = mockMvc.perform(get(BASE + "/tasks").param("size", "0")
                        .cookie(sessionCookie(operator)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andReturn();
        assertThat(validation.getResponse().getContentAsString()).isEqualTo(validationBody);
    }

    @Test
    void pathVariableIsForwardedUriEncoded() throws Exception {
        String operator = login("operator", "operator-password");
        EMULATOR.respond("/external-api/tasks/id with space", 400,
                "{\"status\":400,\"code\":\"VALIDATION_ERROR\",\"message\":\"Идентификатор должен быть UUID\","
                        + "\"path\":\"/external-api/tasks/id with space\"}");

        mockMvc.perform(get(BASE + "/tasks/{businessTaskId}", "id with space").cookie(sessionCookie(operator)))
                .andExpect(status().isBadRequest());

        FakeExternalReadServer.CapturedRequest captured = EMULATOR.lastRequest();
        assertThat(captured.rawPath()).isEqualTo("/external-api/tasks/id%20with%20space");
        assertThat(captured.path()).isEqualTo("/external-api/tasks/id with space");
        assertThat(captured.path()).doesNotContain("/management/");
    }

    @Test
    void upstreamTemporaryErrorReturnsExplicitReadErrorWithoutStaleFallback() throws Exception {
        String operator = login("operator", "operator-password");
        String freshBody = EXECUTIONS_BODY;
        EMULATOR.respond("/external-api/executions", 200, freshBody);

        Instant beforeSuccess = Instant.now();
        mockMvc.perform(get(BASE + "/executions").cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
        Instant afterSuccess = Instant.now();

        EMULATOR.respond("/external-api/executions", 503,
                "{\"status\":503,\"code\":\"TEMPORARILY_UNAVAILABLE\"}");

        MvcResult firstFailure = mockMvc.perform(get(BASE + "/executions").cookie(sessionCookie(operator)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.code").value("EXTERNAL_READ_ERROR"))
                .andExpect(jsonPath("$.path").value(BASE + "/executions"))
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.lastSuccessfulReadAt").isString())
                .andReturn();
        String failureBody = firstFailure.getResponse().getContentAsString();
        assertThat(failureBody).contains("временной ошибкой").contains("503");
        // Никакого скрытого fallback: тело успешной выборки не возвращается, токен не раскрывается.
        assertThat(failureBody).doesNotContain("totalElements").doesNotContain(SERVICE_TOKEN)
                .doesNotContain("Exception");

        Instant lastSuccess = Instant.parse(JSON.readTree(failureBody).get("lastSuccessfulReadAt").asText());
        assertThat(lastSuccess).isBetween(beforeSuccess.minusSeconds(1), afterSuccess.plusSeconds(1));

        // Повторный сбой несёт то же время последнего успеха.
        MvcResult secondFailure = mockMvc.perform(get(BASE + "/executions").cookie(sessionCookie(operator)))
                .andExpect(status().isBadGateway())
                .andReturn();
        Instant repeated = Instant.parse(JSON.readTree(secondFailure.getResponse().getContentAsString())
                .get("lastSuccessfulReadAt").asText());
        assertThat(repeated).isEqualTo(lastSuccess);

        // После восстановления эмулятора прокси снова возвращает свежие данные.
        String recoveredBody = EMPTY_PAGE_BODY;
        EMULATOR.respond("/external-api/executions", 200, recoveredBody);
        MvcResult recovered = mockMvc.perform(get(BASE + "/executions").cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(recovered.getResponse().getContentAsString()).isEqualTo(recoveredBody);
    }

    @Test
    void emptyJournalIsSuccessfulReadAndUpdatesLastSuccess() throws Exception {
        String operator = login("operator", "operator-password");
        EMULATOR.respond("/external-api/results/journal", 200, EMPTY_PAGE_BODY);

        // Пустой успешный журнал — не признак недоступности.
        Instant beforeEmpty = Instant.now();
        mockMvc.perform(get(BASE + "/results").cookie(sessionCookie(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isArray())
                .andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(0));
        Instant afterEmpty = Instant.now();

        EMULATOR.respond("/external-api/results/journal", 503, "{\"status\":503}");
        MvcResult failure = mockMvc.perform(get(BASE + "/results").cookie(sessionCookie(operator)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("EXTERNAL_READ_ERROR"))
                .andReturn();
        Instant lastSuccess = Instant.parse(JSON.readTree(failure.getResponse().getContentAsString())
                .get("lastSuccessfulReadAt").asText());
        assertThat(lastSuccess).isBetween(beforeEmpty.minusSeconds(1), afterEmpty.plusSeconds(1));
    }

    @Test
    void upstreamServiceAuthRejectionIsReadErrorNotUserAuthError() throws Exception {
        String operator = login("operator", "operator-password");
        EMULATOR.respond("/external-api/state", 401,
                "{\"status\":401,\"code\":\"UNAUTHORIZED\",\"message\":\"Неверный сервисный токен\"}");

        MvcResult result = mockMvc.perform(get(BASE + "/state").cookie(sessionCookie(operator)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("EXTERNAL_READ_ERROR"))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("сервисную аутентификацию").doesNotContain(SERVICE_TOKEN);
    }

    @Test
    void upstreamSuccessWithNonJsonBodyIsExplicitReadError() throws Exception {
        String operator = login("operator", "operator-password");
        EMULATOR.respond("/external-api/audit", 200, "this-is-not-json");

        mockMvc.perform(get(BASE + "/audit").cookie(sessionCookie(operator)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("EXTERNAL_READ_ERROR"))
                .andExpect(jsonPath("$.message").isString());
    }

    private void stubAllResources() {
        for (String[] paths : resources().values()) {
            EMULATOR.respond(paths[0], 200, paths[1]);
        }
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
}
