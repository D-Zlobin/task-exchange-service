package com.secreate.emulator.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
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

/**
 * Состояние пресетов WP-03-02 переживает перезапуск эмулятора: активный пресет,
 * счётчики временных отказов, удержанные (HELD), отложенные (SCHEDULED_DELAY)
 * и ручные (MANUAL/PENDING) результаты — строки собственной БД эмулятора.
 * Смена пресета не отменяет запланированные события; после перезапуска
 * недоставленное задание обрабатывается по выбранному пресету без потерь.
 */
@Testcontainers
class ScenarioPresetRestartTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    private static final String TOKEN = "secreate-local-service-token";
    private static final String OWNER_LOGIN = "owner";
    private static final String OWNER_PASSWORD = "owner-password";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void presetStatePlannedDeliveriesAndFailureCountersSurviveRestart() throws Exception {
        UUID taskTemporary = UUID.randomUUID();
        UUID taskLost = UUID.randomUUID();
        UUID taskDelayed = UUID.randomUUID();
        UUID taskManual = UUID.randomUUID();
        UUID temporaryOperation = UUID.randomUUID();

        ConfigurableApplicationContext first = start();
        try {
            String port = port(first);
            String cookie = login(port);
            setScenario(port, cookie, "THREE_TEMPORARY_FAILURES");
            assertThat(submit(port, taskTemporary, temporaryOperation)).isEqualTo(503);

            setScenario(port, cookie, "LOST_RESPONSE_AFTER_EXECUTION");
            assertThat(submit(port, taskLost, UUID.randomUUID()))
                    .as("ответ возвращается после короткого удержания из профиля теста")
                    .isEqualTo(202);

            setScenario(port, cookie, "DELAYED_RESULT_10S");
            assertThat(submit(port, taskDelayed, UUID.randomUUID())).isEqualTo(202);

            setScenario(port, cookie, "MANUAL_RESULT_DELIVERY");
            assertThat(submit(port, taskManual, UUID.randomUUID())).isEqualTo(202);

            setScenario(port, cookie, "UNAVAILABLE");
        } finally {
            first.close();
        }

        ConfigurableApplicationContext second = start();
        try {
            JdbcTemplate jdbc = second.getBean(JdbcTemplate.class);
            String port = port(second);

            assertThat(jdbc.queryForObject("SELECT active_preset FROM scenario_state WHERE id = 1", String.class))
                    .isEqualTo("UNAVAILABLE");
            assertThat(jdbc.queryForObject(
                    "SELECT temporary_failure_count FROM external_task WHERE business_task_id = ?",
                    Integer.class, taskTemporary)).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT status FROM external_task WHERE business_task_id = ?",
                    String.class, taskTemporary)).isEqualTo("NOT_ACCEPTED");
            assertThat(jdbc.queryForObject(
                    "SELECT outcome FROM incoming_operation WHERE operation_id = ?",
                    String.class, temporaryOperation)).isEqualTo("TEMPORARY_ERROR");

            Long lostSeq = latestResultSeq(jdbc, taskLost);
            assertThat(jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                    String.class, lostSeq)).isEqualTo("HELD");
            Long delayedSeq = latestResultSeq(jdbc, taskDelayed);
            assertThat(jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                    String.class, delayedSeq)).isEqualTo("SCHEDULED_DELAY");
            OffsetDateTime delayedCreated = jdbc.queryForObject(
                    "SELECT created_at FROM result WHERE seq = ?",
                    (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class), delayedSeq);
            OffsetDateTime delayedScheduled = jdbc.queryForObject(
                    "SELECT scheduled_delivery_at FROM result WHERE seq = ?",
                    (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class), delayedSeq);
            assertThat(ChronoUnit.SECONDS.between(delayedCreated, delayedScheduled)).isBetween(9L, 11L);
            Long manualSeq = latestResultSeq(jdbc, taskManual);
            assertThat(jdbc.queryForObject("SELECT delivery_mode FROM result WHERE seq = ?",
                    String.class, manualSeq)).isEqualTo("MANUAL");
            assertThat(jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                    String.class, manualSeq)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM external_audit WHERE action = 'SCENARIO_CHANGED'", Long.class))
                    .isEqualTo(5);

            String cookie = login(port);
            setScenario(port, cookie, "NORMAL");
            assertThat(jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                    String.class, lostSeq))
                    .as("смена пресета не отменяет удержание; его снимает callback-диспетчер")
                    .isEqualTo("HELD");

            assertThat(submit(port, taskTemporary, UUID.randomUUID())).isEqualTo(202);
            assertThat(jdbc.queryForObject(
                    "SELECT status FROM external_task WHERE business_task_id = ?",
                    String.class, taskTemporary)).isEqualTo("EXECUTION_SUCCEEDED");
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM execution e JOIN external_task t ON t.id = e.task_id "
                            + "WHERE t.business_task_id = ?", Long.class, taskTemporary)).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT temporary_failure_count FROM external_task WHERE business_task_id = ?",
                    Integer.class, taskTemporary)).isEqualTo(1);
        } finally {
            second.close();
        }
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(com.secreate.emulator.EmulatorApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties(Map.of(
                        "EMULATOR_DB_URL", POSTGRES.getJdbcUrl(),
                        "EMULATOR_DB_USERNAME", POSTGRES.getUsername(),
                        "EMULATOR_DB_PASSWORD", POSTGRES.getPassword(),
                        "emulator.faults.lost-response-block-ms", "400"))
                .run("--server.port=0");
    }

    private static String port(ConfigurableApplicationContext context) {
        return context.getEnvironment().getProperty("local.server.port");
    }

    private static String login(String port) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("login", OWNER_LOGIN);
        body.put("password", OWNER_PASSWORD);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/management/api/auth/login",
                new HttpEntity<>(MAPPER.writeValueAsString(body), jsonHeaders()), String.class);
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

    private static void setScenario(String port, String cookie, String preset) throws Exception {
        HttpHeaders headers = jsonHeaders();
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> response = new RestTemplate().exchange(
                "http://localhost:" + port + "/management/api/scenario", HttpMethod.PUT,
                new HttpEntity<>("{\"scenario\":\"" + preset + "\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).as("смена пресета на %s", preset).isEqualTo(200);
        JsonNode state = MAPPER.readTree(response.getBody());
        assertThat(state.get("activeScenario").asText()).isEqualTo(preset);
    }

    private static int submit(String port, UUID businessTaskId, UUID operationId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", operationId.toString());
        body.put("title", "Название");
        body.put("description", "Описание");
        HttpHeaders headers = jsonHeaders();
        headers.set("X-Service-Token", TOKEN);
        try {
            ResponseEntity<String> response = new RestTemplate().postForEntity(
                    "http://localhost:" + port + "/external-api/tasks",
                    new HttpEntity<>(MAPPER.writeValueAsString(body), headers), String.class);
            assertThat(response.getBody()).isNotNull();
            return response.getStatusCode().value();
        } catch (HttpClientErrorException | HttpServerErrorException exception) {
            return exception.getStatusCode().value();
        }
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static Long latestResultSeq(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT r.seq FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY r.seq DESC LIMIT 1", Long.class, businessTaskId);
    }
}
