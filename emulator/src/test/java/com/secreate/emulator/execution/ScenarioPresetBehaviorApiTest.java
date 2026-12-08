package com.secreate.emulator.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Профильные проверки WP-03-02: все восемь фиксированных пресетов против
 * реальной PostgreSQL 16 и HTTP-контура на случайном порту. Граница трёх
 * временных отказов, воспроизводимый повтор operationId без изменения
 * счётчиков, удержание/задержка/ручной режим доставки через сохранённые поля
 * delivery_status/delivery_mode и неизменность прошлых записей при смене
 * пресета. Длительная реальная доставка DELAYED_RESULT_10S (10 с) сознательно
 * не ожидается: проверяются только сохранённый результат и план
 * scheduled_delivery_at; реальный сценарий — WP-03-14.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "emulator.faults.lost-response-block-ms=3000")
@ActiveProfiles("local")
@Testcontainers
class ScenarioPresetBehaviorApiTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    private static final String TOKEN = "secreate-local-service-token";
    private static final String URL = "/external-api/tasks";
    private static final String OWNER_LOGIN = "owner";
    private static final String OWNER_PASSWORD = "owner-password";

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    ObjectMapper objectMapper;

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    // ------------------------------------------------------------------
    // UNAVAILABLE
    // ------------------------------------------------------------------

    @Test
    void unavailableReturns503WithoutExecutionAndKeepsConsoleAvailable() throws Exception {
        setScenario("UNAVAILABLE");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        JsonNode error = objectMapper.readTree(response.getBody());
        assertThat(error.get("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
        assertThat(error.get("status").asInt()).isEqualTo(503);
        assertThat(error.get("path").asText()).isEqualTo(URL);
        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("NOT_ACCEPTED");
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(operationOutcome(businessTaskId)).isEqualTo("TEMPORARY_ERROR");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();

        String cookie = login();
        ResponseEntity<String> state = get("/management/api/state", cookie);
        assertThat(state.getStatusCode().value()).isEqualTo(200);
        assertThat(objectMapper.readTree(state.getBody()).get("activeScenario").asText()).isEqualTo("UNAVAILABLE");
    }

    // ------------------------------------------------------------------
    // THREE_TEMPORARY_FAILURES
    // ------------------------------------------------------------------

    @Test
    void threeTemporaryFailuresBoundaryThenNormalBehavior() throws Exception {
        setScenario("THREE_TEMPORARY_FAILURES");
        UUID businessTaskId = UUID.randomUUID();

        for (int i = 1; i <= 3; i++) {
            ResponseEntity<String> rejection = postTask(businessTaskId, UUID.randomUUID());
            assertThat(rejection.getStatusCode().value()).as("операция %s", i).isEqualTo(503);
        }
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class)).isEqualTo(3);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(3);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("NOT_ACCEPTED");

        ResponseEntity<String> accepted = postTask(businessTaskId, UUID.randomUUID());
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);
        assertThat(objectMapper.readTree(accepted.getBody()).get("status").asText()).isEqualTo("ACCEPTED");

        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("счётчик сохраняется после успешной обработки").isEqualTo(3);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(operationOutcome(businessTaskId))
                .as("последняя операция принята после границы трёх ошибок").isEqualTo("ACCEPTED");

        ResponseEntity<String> repeat = postTask(businessTaskId, UUID.randomUUID());
        assertThat(repeat.getStatusCode().value()).isEqualTo(202);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(5);
        assertThat(countByBusinessTaskId("execution", businessTaskId))
                .as("повторные операции не создают второе исполнение").isEqualTo(1);
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class)).isEqualTo(3);
    }

    @Test
    void duplicateOperationIdReplaysRecordedTemporaryErrorWithoutCounterChange() throws Exception {
        setScenario("THREE_TEMPORARY_FAILURES");
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();

        assertThat(postTask(businessTaskId, operationId).getStatusCode().value()).isEqualTo(503);
        ResponseEntity<String> replay = postTask(businessTaskId, operationId);

        assertThat(replay.getStatusCode().value())
                .as("повтор той же операции воспроизводит записанный исход").isEqualTo(503);
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("повтор не изменяет счётчик").isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
    }

    @Test
    void alreadyExecutedTaskIsOnlyJournaledUnderThreeTemporaryFailures() throws Exception {
        setScenario("NORMAL");
        UUID businessTaskId = UUID.randomUUID();
        assertThat(postTask(businessTaskId, UUID.randomUUID()).getStatusCode().value()).isEqualTo(202);

        setScenario("THREE_TEMPORARY_FAILURES");
        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(operationOutcome(businessTaskId)).isEqualTo("ACCEPTED");
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("исполненное задание не получает новые временные отказы").isZero();
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // LOST_RESPONSE_AFTER_EXECUTION
    // ------------------------------------------------------------------

    @Test
    void lostResponseKeepsExecutionAndResultAndHoldsCallbackUntilNormal() throws Exception {
        setScenario("LOST_RESPONSE_AFTER_EXECUTION");
        UUID businessTaskId = UUID.randomUUID();
        UUID firstOperationId = UUID.randomUUID();

        assertThatThrownBy(() -> postTaskShortTimeout(businessTaskId, firstOperationId))
                .as("синхронный ответ теряется, клиент получает таймаут")
                .isInstanceOf(ResourceAccessException.class);

        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(operationOutcome(businessTaskId)).isEqualTo("ACCEPTED");
        assertThat(operationFlag(businessTaskId, "sync_response_lost")).isTrue();
        assertThat(countByBusinessTaskId("execution", businessTaskId))
                .as("исполнение сохранено, несмотря на потерю ответа").isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(resultField(businessTaskId, "delivery_status", String.class)).isEqualTo("HELD");
        assertThat(resultField(businessTaskId, "delivery_mode", String.class)).isEqualTo("AUTOMATIC");
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");

        UUID retryOperationId = UUID.randomUUID();
        assertThatThrownBy(() -> postTaskShortTimeout(businessTaskId, retryOperationId))
                .as("повтор с новым operationId также теряет ответ, не повторяя исполнение")
                .isInstanceOf(ResourceAccessException.class);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(2);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);

        setScenario("NORMAL");
        assertThat(resultField(businessTaskId, "delivery_status", String.class))
                .as("диспетчер callback отдельного пакета снимет удержание; запись результата не меняется")
                .isEqualTo("HELD");

        ResponseEntity<String> afterNormal = postTask(businessTaskId, UUID.randomUUID());
        assertThat(afterNormal.getStatusCode().value()).isEqualTo(202);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // PERMANENT_CONTENT_REJECTION
    // ------------------------------------------------------------------

    @Test
    void permanentContentRejectionReturns422BeforeExecution() throws Exception {
        setScenario("PERMANENT_CONTENT_REJECTION");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(422);
        JsonNode error = objectMapper.readTree(response.getBody());
        assertThat(error.get("code").asText()).isEqualTo("PERMANENT_CONTENT_REJECTION");
        assertThat(error.get("status").asInt()).isEqualTo(422);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(operationOutcome(businessTaskId)).isEqualTo("PERMANENT_REJECTION");
        assertThat(operationErrorCode(businessTaskId)).isNotBlank();
        assertThat(operationErrorMessage(businessTaskId)).isNotBlank();
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("REJECTED_CONTENT");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();
    }

    // ------------------------------------------------------------------
    // EXECUTION_FAILURE
    // ------------------------------------------------------------------

    @Test
    void executionFailureProducesSingleFailureExecutionAndFailureResult() throws Exception {
        setScenario("EXECUTION_FAILURE");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(executionField(businessTaskId, "outcome", String.class)).isEqualTo("FAILURE");
        assertThat(executionField(businessTaskId, "failure_reason", String.class)).isNotBlank();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(resultField(businessTaskId, "outcome", String.class)).isEqualTo("FAILURE");
        assertThat(resultField(businessTaskId, "error_message", String.class)).isNotBlank();
        assertThat(resultField(businessTaskId, "payload")).isNull();
        assertThat(resultField(businessTaskId, "delivery_mode", String.class)).isEqualTo("AUTOMATIC");
        assertThat(resultField(businessTaskId, "delivery_status", String.class)).isEqualTo("PENDING");
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_FAILED");
    }

    // ------------------------------------------------------------------
    // DELAYED_RESULT_10S
    // ------------------------------------------------------------------

    @Test
    void delayedResultIsSavedImmediatelyWithScheduledDeliveryAtPlusTenSeconds() throws Exception {
        setScenario("DELAYED_RESULT_10S");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(resultField(businessTaskId, "delivery_status", String.class)).isEqualTo("SCHEDULED_DELAY");
        OffsetDateTime createdAt = resultTime(businessTaskId, "created_at");
        OffsetDateTime scheduledAt = resultTime(businessTaskId, "scheduled_delivery_at");
        long deltaSeconds = ChronoUnit.SECONDS.between(createdAt, scheduledAt);
        assertThat(deltaSeconds)
                .as("scheduled_delivery_at = created_at + 10 с")
                .isBetween(9L, 11L);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // MANUAL_RESULT_DELIVERY
    // ------------------------------------------------------------------

    @Test
    void manualResultDeliveryKeepsResultPendingWithoutCallback() throws Exception {
        setScenario("MANUAL_RESULT_DELIVERY");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(resultField(businessTaskId, "delivery_mode", String.class)).isEqualTo("MANUAL");
        assertThat(resultField(businessTaskId, "delivery_status", String.class)).isEqualTo("PENDING");
        assertThat(resultField(businessTaskId, "scheduled_delivery_at")).isNull();
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");
    }

    // ------------------------------------------------------------------
    // Общее: смена пресета не переписывает прошлое и не отменяет события
    // ------------------------------------------------------------------

    @Test
    void presetChangeDoesNotRewritePastOperationsOrCancelPlannedDeliveries() throws Exception {
        setScenario("DELAYED_RESULT_10S");
        UUID delayedTaskId = UUID.randomUUID();
        assertThat(postTask(delayedTaskId, UUID.randomUUID()).getStatusCode().value()).isEqualTo(202);

        setScenario("UNAVAILABLE");
        UUID rejectedTaskId = UUID.randomUUID();
        assertThat(postTask(rejectedTaskId, UUID.randomUUID()).getStatusCode().value()).isEqualTo(503);

        setScenario("MANUAL_RESULT_DELIVERY");
        UUID manualTaskId = UUID.randomUUID();
        assertThat(postTask(manualTaskId, UUID.randomUUID()).getStatusCode().value()).isEqualTo(202);

        assertThat(resultField(delayedTaskId, "delivery_status", String.class))
                .as("запланированная отложенная доставка не отменена сменой пресета")
                .isEqualTo("SCHEDULED_DELAY");
        assertThat(operationPreset(delayedTaskId)).isEqualTo("DELAYED_RESULT_10S");
        assertThat(operationPreset(rejectedTaskId)).isEqualTo("UNAVAILABLE");
        assertThat(operationOutcome(rejectedTaskId)).isEqualTo("TEMPORARY_ERROR");
        assertThat(operationPreset(manualTaskId)).isEqualTo("MANUAL_RESULT_DELIVERY");
        assertThat(resultField(manualTaskId, "delivery_status", String.class)).isEqualTo("PENDING");
        assertThat(countByBusinessTaskId("execution", delayedTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("execution", manualTaskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void setScenario(String preset) throws Exception {
        String cookie = login();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> response = restTemplate.exchange("/management/api/scenario", HttpMethod.PUT,
                new HttpEntity<>("{\"scenario\":\"" + preset + "\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).as("смена пресета на %s", preset).isEqualTo(200);
        assertThat(objectMapper.readTree(response.getBody()).get("activeScenario").asText()).isEqualTo(preset);
    }

    private String login() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"login\":\"" + OWNER_LOGIN + "\",\"password\":\"" + OWNER_PASSWORD + "\"}";
        ResponseEntity<String> response = restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет Set-Cookie сессии владельца"));
        String valuePart = cookie.substring("EMULATOR_OWNER_SESSION=".length());
        int delimiter = valuePart.indexOf(';');
        return "EMULATOR_OWNER_SESSION=" + (delimiter >= 0 ? valuePart.substring(0, delimiter) : valuePart);
    }

    private ResponseEntity<String> get(String path, String cookieHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, cookieHeader);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> postTask(UUID businessTaskId, UUID operationId) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", TOKEN);
        return restTemplate.postForEntity(URL, new HttpEntity<>(bodyJson(businessTaskId, operationId), headers),
                String.class);
    }

    /** Отправка с коротким таймаутом: клиент получает таймаут, пока сервер удерживает ответ. */
    private void postTaskShortTimeout(UUID businessTaskId, UUID operationId) throws Exception {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(800);
        RestTemplate shortTimeout = new RestTemplate(factory);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", TOKEN);
        shortTimeout.postForEntity("http://localhost:" + port + URL,
                new HttpEntity<>(bodyJson(businessTaskId, operationId), headers), String.class);
    }

    private String bodyJson(UUID businessTaskId, UUID operationId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", operationId.toString());
        body.put("title", "Название");
        body.put("description", "Описание");
        return objectMapper.writeValueAsString(body);
    }

    private long countByBusinessTaskId(String table, UUID businessTaskId) {
        if ("external_task".equals(table)) {
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM external_task WHERE business_task_id = ?", Long.class, businessTaskId);
        }
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " t JOIN external_task et ON et.id = t.task_id "
                        + "WHERE et.business_task_id = ?", Long.class, businessTaskId);
    }

    private <T> T taskField(UUID businessTaskId, String column, Class<T> type) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM external_task WHERE business_task_id = ?", type, businessTaskId);
    }

    private <T> T resultField(UUID businessTaskId, String column, Class<T> type) {
        return jdbcTemplate.queryForObject(
                "SELECT r." + column + " FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY r.seq DESC LIMIT 1", type, businessTaskId);
    }

    private Object resultField(UUID businessTaskId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT r." + column + " FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY r.seq DESC LIMIT 1", Object.class, businessTaskId);
    }

    private OffsetDateTime resultTime(UUID businessTaskId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT r." + column + " FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY r.seq DESC LIMIT 1",
                (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class), businessTaskId);
    }

    private <T> T executionField(UUID businessTaskId, String column, Class<T> type) {
        return jdbcTemplate.queryForObject(
                "SELECT e." + column + " FROM execution e JOIN external_task t ON t.id = e.task_id "
                        + "WHERE t.business_task_id = ?", type, businessTaskId);
    }

    private String operationOutcome(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT io.outcome FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY io.id DESC LIMIT 1", String.class, businessTaskId);
    }

    private String operationPreset(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT io.active_preset FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY io.id DESC LIMIT 1", String.class, businessTaskId);
    }

    private String operationErrorCode(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT io.error_code FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ?", String.class, businessTaskId);
    }

    private String operationErrorMessage(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT io.error_message FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ?", String.class, businessTaskId);
    }

    private Boolean operationFlag(UUID businessTaskId, String column) {
        return jdbcTemplate.queryForObject(
                "SELECT io." + column + " FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY io.id DESC LIMIT 1", Boolean.class, businessTaskId);
    }
}
