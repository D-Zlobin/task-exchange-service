package com.secreate.emulator.management.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.management.ManagementApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-03-02 для PUT /management/api/scenario
 * (operationId managementSetScenario): смена сохраняется в scenario_state с
 * авторством текущего владельца, дублируется во внешнем аудите
 * SCENARIO_CHANGED с прежним и новым пресетом, возвращает новое состояние
 * эмулятора; прошлые операции, исполнения и результаты не редактируются;
 * некорректные тела отклоняются с 400, анонимный доступ — 401.
 *
 * Тесты намеренно независимы от порядка исполнения: контейнер PostgreSQL
 * разделяется всеми наследниками ManagementApiTestBase, поэтому каждый тест
 * сам устанавливает исходный пресет NORMAL (при необходимости) и сравнивает
 * журналы по дельтам, а не по абсолютным значениям.
 */
class ScenarioManagementApiTest extends ManagementApiTestBase {

    private static final String URL = "/management/api/scenario";
    private static final String[] ALL_PRESETS = {
            "NORMAL", "UNAVAILABLE", "THREE_TEMPORARY_FAILURES", "LOST_RESPONSE_AFTER_EXECUTION",
            "PERMANENT_CONTENT_REJECTION", "EXECUTION_FAILURE", "DELAYED_RESULT_10S", "MANUAL_RESULT_DELIVERY"
    };

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void anonymousPutIsRejected() {
        long before = scenarioChangedCount();
        ResponseEntity<String> response = put("{\"scenario\":\"UNAVAILABLE\"}", null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertNoStackTrace(response.getBody());
        assertThat(scenarioChangedCount() - before)
                .as("неаутентифицированная смена не пишет аудит").isZero();
    }

    @Test
    void validChangeReturnsNewStateAndWritesScenarioChangedAudit() throws Exception {
        String cookie = sessionCookie();
        putOk(cookie, "NORMAL");
        long before = scenarioChangedCount();

        ResponseEntity<String> response = put("{\"scenario\":\"UNAVAILABLE\"}", cookie);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode state = MAPPER.readTree(response.getBody());
        assertThat(state.get("activeScenario").asText()).isEqualTo("UNAVAILABLE");
        assertThat(state.properties())
                .extracting(java.util.Map.Entry::getKey)
                .containsExactlyInAnyOrder("activeScenario", "tasksReceived", "operationsReceived",
                        "executionsCompleted", "resultsPendingDelivery");
        assertThat(state.get("tasksReceived").asLong()).isEqualTo(tableCount("external_task"));
        assertThat(state.get("resultsPendingDelivery").asLong())
                .isEqualTo(tableCount("result WHERE delivery_status <> 'DELIVERED'"));

        Long ownerId = ownerId();
        assertThat(currentPreset()).isEqualTo("UNAVAILABLE");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT updated_by_owner_account_id FROM scenario_state WHERE id = 1", Long.class))
                .as("авторство — текущий владелец сессии").isEqualTo(ownerId);

        List<AuditRow> audit = scenarioChangedRows();
        assertThat(audit.size() - before).isEqualTo(1);
        AuditRow change = audit.get(audit.size() - 1);
        assertThat(change.actorKind()).isEqualTo("USER");
        assertThat(change.actorOwnerAccountId()).isEqualTo(ownerId);
        assertThat(change.presetAtAction()).isEqualTo("NORMAL");
        assertThat(change.presetTo()).isEqualTo("UNAVAILABLE");
        assertThat(change.occurredAt()).isNotNull();

        putOk(cookie, "NORMAL");
        List<AuditRow> afterRevert = scenarioChangedRows();
        assertThat(afterRevert.size() - before).isEqualTo(2);
        AuditRow revert = afterRevert.get(afterRevert.size() - 1);
        assertThat(revert.presetAtAction()).isEqualTo("UNAVAILABLE");
        assertThat(revert.presetTo()).isEqualTo("NORMAL");
        assertThat(currentPreset()).isEqualTo("NORMAL");
    }

    @Test
    void everyFixedPresetIsAccepted() throws Exception {
        String cookie = sessionCookie();
        try {
            for (String preset : ALL_PRESETS) {
                ResponseEntity<String> response = put("{\"scenario\":\"" + preset + "\"}", cookie);
                assertThat(response.getStatusCode().value()).as("пресет %s", preset).isEqualTo(200);
                assertThat(MAPPER.readTree(response.getBody()).get("activeScenario").asText()).isEqualTo(preset);
                assertThat(currentPreset()).isEqualTo(preset);
            }
        } finally {
            putOk(cookie, "NORMAL");
        }
    }

    @Test
    void invalidScenarioRequestsAreRejectedWith400() throws Exception {
        String cookie = sessionCookie();
        String presetBefore = currentPreset();
        long auditBefore = scenarioChangedCount();

        ResponseEntity<String> unknownPreset = put("{\"scenario\":\"BOGUS\"}", cookie);
        assertThat(unknownPreset.getStatusCode().value()).isEqualTo(400);
        JsonNode error = MAPPER.readTree(unknownPreset.getBody());
        assertThat(error.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.get("status").asInt()).isEqualTo(400);
        assertThat(error.get("path").asText()).isEqualTo(URL);
        assertNoStackTrace(unknownPreset.getBody());

        assertThat(put("{}", cookie).getStatusCode().value()).isEqualTo(400);
        assertThat(put("{\"scenario\":\"NORMAL\",\"extra\":true}", cookie).getStatusCode().value())
                .as("поле вне схемы отклоняется").isEqualTo(400);
        assertThat(put("{\"scenario\":42}", cookie).getStatusCode().value())
                .as("не строковый пресет отклоняется").isEqualTo(400);

        assertThat(currentPreset()).as("отклонённые запросы не меняют пресет").isEqualTo(presetBefore);
        assertThat(scenarioChangedCount() - auditBefore).isZero();
    }

    @Test
    void malformedJsonIsRejectedWith400() throws Exception {
        String cookie = sessionCookie();
        String presetBefore = currentPreset();

        ResponseEntity<String> response = putRaw("{not json", cookie);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(MAPPER.readTree(response.getBody()).get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(currentPreset()).isEqualTo(presetBefore);
    }

    @Test
    void repeatedPutOfSamePresetIsRecordedAsOwnerAction() throws Exception {
        String cookie = sessionCookie();
        long before = scenarioChangedCount();
        try {
            putOk(cookie, "UNAVAILABLE");
            putOk(cookie, "UNAVAILABLE");

            assertThat(scenarioChangedRows().size() - before).isEqualTo(2);
            assertThat(currentPreset()).isEqualTo("UNAVAILABLE");
        } finally {
            putOk(cookie, "NORMAL");
        }
    }

    @Test
    void scenarioChangeDoesNotRewriteExternalJournals() throws Exception {
        String cookie = sessionCookie();
        putOk(cookie, "NORMAL");
        UUID businessTaskId = UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", "secreate-local-service-token");
        String submit = "{\"businessTaskId\":\"" + businessTaskId + "\",\"operationId\":\"" + UUID.randomUUID()
                + "\",\"title\":\"Название\",\"description\":\"Описание\"}";
        ResponseEntity<String> accepted = restTemplate.postForEntity("/external-api/tasks",
                new HttpEntity<>(submit, headers), String.class);
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);

        putOk(cookie, "UNAVAILABLE");
        putOk(cookie, "EXECUTION_FAILURE");
        putOk(cookie, "NORMAL");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT active_preset FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ?", String.class, businessTaskId))
                .as("снапшот пресета прошлой операции не переписан").isEqualTo("NORMAL");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT r.created_under_preset FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ?", String.class, businessTaskId)).isEqualTo("NORMAL");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT r.delivery_status FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ?", String.class, businessTaskId)).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM execution e JOIN external_task t ON t.id = e.task_id "
                        + "WHERE t.business_task_id = ?", Long.class, businessTaskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void putOk(String cookie, String preset) {
        ResponseEntity<String> response = put("{\"scenario\":\"" + preset + "\"}", cookie);
        assertThat(response.getStatusCode().value()).as("смена пресета на %s", preset).isEqualTo(200);
    }

    private ResponseEntity<String> put(String body, String cookieHeader) {
        return putRaw(body, cookieHeader);
    }

    private ResponseEntity<String> putRaw(String body, String cookieHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (cookieHeader != null) {
            headers.set(HttpHeaders.COOKIE, cookieHeader);
        }
        return restTemplate.exchange(URL, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    private String sessionCookie() {
        ResponseEntity<String> login = login(OWNER_LOGIN, OWNER_PASSWORD);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        return SESSION_COOKIE_NAME + "=" + sessionCookieValue(login);
    }

    private String currentPreset() {
        return jdbcTemplate.queryForObject("SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
    }

    private long scenarioChangedCount() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_audit WHERE action = 'SCENARIO_CHANGED'", Long.class);
        return count == null ? 0 : count;
    }

    private long tableCount(String from) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + from, Long.class);
        return count == null ? 0 : count;
    }

    private Long ownerId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM owner_account WHERE login = ?", Long.class, OWNER_LOGIN);
    }

    private List<AuditRow> scenarioChangedRows() {
        return jdbcTemplate.query("""
                        SELECT actor_kind, actor_owner_account_id, preset_at_action, preset_to, occurred_at
                        FROM external_audit
                        WHERE action = 'SCENARIO_CHANGED'
                        ORDER BY id
                        """,
                (rs, rowNum) -> new AuditRow(
                        rs.getString("actor_kind"),
                        (Long) rs.getObject("actor_owner_account_id"),
                        rs.getString("preset_at_action"),
                        rs.getString("preset_to"),
                        rs.getObject("occurred_at", OffsetDateTime.class)));
    }

    private record AuditRow(String actorKind, Long actorOwnerAccountId, String presetAtAction, String presetTo,
                            OffsetDateTime occurredAt) {
    }
}
