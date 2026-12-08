package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /external-api/audit: внешний аудит действий владельца — смена пресета,
 * создание исправленного результата, ручная доставка (USER, логин владельца)
 * и автоматические доставки (SYSTEM). Записи содержат автора, время, пресет и
 * ссылки на связанные результаты; журнал соответствует таблице external_audit
 * и доступен только для чтения. Фильтр по типу действия, контрактные
 * сортировки (occurredAt/auditId/actor), zero-based пагинация; невалидные
 * параметры — 400.
 */
class ExternalAuditApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void entriesExposeActorPresetAndResultLinks() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 12, 0, 0, 0, ZoneOffset.UTC);
        long ownerId = ownerAccountId();
        long taskId = insertTask(UUID.randomUUID(), "Аудит-связки", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(1), null);
        UUID executionResultId = UUID.randomUUID();
        long executionSeq = insertResult(executionResultId, taskId, operationPk, "SUCCESS", "DELIVERED",
                base.plusMinutes(2), base.plusMinutes(2));
        UUID correctedResultId = UUID.randomUUID();
        long correctedSeq = insertCorrectedResult(correctedResultId, taskId, "SUCCESS", "PENDING",
                base.plusMinutes(3), base.plusMinutes(3));

        long scenarioAuditId = insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL",
                "MANUAL_RESULT_DELIVERY", null, null, null, base.plusMinutes(4));
        long correctedAuditId = insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId,
                "MANUAL_RESULT_DELIVERY", null, correctedSeq, null, null, base.plusMinutes(5));
        long commandId = insertCommand("MANUAL",
                "[\"" + correctedResultId + "\",\"" + executionResultId + "\",\"" + correctedResultId + "\"]",
                ownerId, "MANUAL_RESULT_DELIVERY");
        long releaseAuditId = insertAudit("RESULTS_RELEASED", "USER", ownerId, "MANUAL_RESULT_DELIVERY",
                null, null, commandId,
                "{\"resultIds\":[\"" + correctedResultId + "\",\"" + executionResultId + "\",\""
                        + correctedResultId + "\"]}",
                base.plusMinutes(6));
        // С V4 RESULT_DELIVERED ссылается и на результат, и на команду доставки.
        long automaticCommandId = insertCommand("AUTOMATIC", "[]", null, "MANUAL_RESULT_DELIVERY");
        long deliveredAuditId = insertAudit("RESULT_DELIVERED", "SYSTEM", null, "MANUAL_RESULT_DELIVERY",
                null, executionSeq, automaticCommandId, "{\"resultSeq\":" + executionSeq + "}",
                base.plusMinutes(7));

        JsonNode page = getOk("/external-api/audit?size=100&sort=occurredAt,asc");
        Map<Long, JsonNode> byId = new java.util.HashMap<>();
        for (JsonNode row : page.get("content")) {
            byId.put(row.get("auditId").asLong(), row);
        }

        JsonNode scenario = byId.get(scenarioAuditId);
        assertThat(scenario.get("actor").asText()).isEqualTo(OWNER_LOGIN);
        assertThat(scenario.get("actorKind").asText()).isEqualTo("USER");
        assertThat(scenario.get("action").asText()).isEqualTo("SCENARIO_CHANGED");
        assertThat(scenario.get("scenario").asText()).isEqualTo("MANUAL_RESULT_DELIVERY");
        assertThat(scenario.has("resultIds")).as("смена пресета не связана с результатами").isFalse();
        assertThat(OffsetDateTime.parse(scenario.get("occurredAt").asText())).isEqualTo(base.plusMinutes(4));

        JsonNode corrected = byId.get(correctedAuditId);
        assertThat(corrected.get("actor").asText()).isEqualTo(OWNER_LOGIN);
        assertThat(corrected.get("action").asText()).isEqualTo("CORRECTED_RESULT_CREATED");
        assertThat(corrected.get("scenario").isNull()).isTrue();
        assertThat(corrected.get("resultIds")).hasSize(1);
        assertThat(corrected.get("resultIds").get(0).asText()).isEqualTo(correctedResultId.toString());

        JsonNode release = byId.get(releaseAuditId);
        assertThat(release.get("actor").asText()).isEqualTo(OWNER_LOGIN);
        assertThat(release.get("action").asText()).isEqualTo("RESULTS_RELEASED");
        List<String> released = new ArrayList<>();
        release.get("resultIds").forEach(node -> released.add(node.asText()));
        assertThat(released).as("порядок и намеренный дубль команды сохраняются")
                .containsExactly(correctedResultId.toString(), executionResultId.toString(),
                        correctedResultId.toString());

        JsonNode delivered = byId.get(deliveredAuditId);
        assertThat(delivered.get("actor").asText()).isEqualTo("SYSTEM");
        assertThat(delivered.get("actorKind").asText()).isEqualTo("SYSTEM");
        assertThat(delivered.get("action").asText()).isEqualTo("RESULT_DELIVERED");
        assertThat(delivered.get("scenario").isNull()).isTrue();
        assertThat(delivered.get("resultIds")).hasSize(1);
        assertThat(delivered.get("resultIds").get(0).asText()).isEqualTo(executionResultId.toString());

        for (JsonNode row : page.get("content")) {
            assertThat(row.properties()).extracting(Map.Entry::getKey)
                    .as("поля AuditEntry без additionalProperties")
                    .contains("auditId", "occurredAt", "actor", "actorKind", "action", "scenario");
        }
    }

    @Test
    void auditRowsMatchDatabaseJournal() {
        JsonNode page = getOk("/external-api/audit?size=100&sort=auditId,asc");
        List<Long> actualIds = new ArrayList<>();
        page.get("content").findValues("auditId").forEach(node -> actualIds.add(node.asLong()));
        List<Long> expectedIds = jdbcTemplate.queryForList(
                "SELECT id FROM external_audit ORDER BY id ASC LIMIT 100", Long.class);
        assertThat(actualIds).isEqualTo(expectedIds);
        long expectedTotal = jdbcTemplate.queryForObject("SELECT count(*) FROM external_audit", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expectedTotal);
    }

    @Test
    void actionFilterMatchesDatabase() {
        JsonNode page = getOk("/external-api/audit?action=RESULT_DELIVERED&size=100");
        long expected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_audit WHERE action = 'RESULT_DELIVERED'", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expected);
        for (JsonNode row : page.get("content")) {
            assertThat(row.get("action").asText()).isEqualTo("RESULT_DELIVERED");
            assertThat(row.get("actorKind").asText()).isEqualTo("SYSTEM");
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        assertOrder("sort=occurredAt,asc",
                "ORDER BY a.occurred_at ASC, a.id ASC");
        assertOrder("sort=occurredAt,desc",
                "ORDER BY a.occurred_at DESC, a.id DESC");
        assertOrder("sort=auditId,asc",
                "ORDER BY a.id ASC, a.id ASC");
        assertOrder("sort=actor,asc",
                "ORDER BY COALESCE(oa.login, 'SYSTEM') ASC, a.id ASC");
        assertOrder("",
                "ORDER BY a.occurred_at DESC, a.id DESC");
    }

    @Test
    void paginationIsZeroBased() {
        int size = 2;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM external_audit", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/external-api/audit?size=" + size + "&page=0&sort=auditId,asc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);

        List<Long> ordered = new ArrayList<>();
        for (int page = 0; page < totalPages; page++) {
            for (JsonNode row : getOk("/external-api/audit?size=" + size + "&page=" + page
                    + "&sort=auditId,asc").get("content")) {
                ordered.add(row.get("auditId").asLong());
            }
        }
        List<Long> expected = jdbcTemplate.queryForList(
                "SELECT id FROM external_audit ORDER BY id ASC", Long.class);
        assertThat(ordered).isEqualTo(expected);
    }

    @Test
    void invalidParametersAreRejectedWithErrorResponse() {
        List<String> queries = List.of(
                "action=UNKNOWN_ACTION",
                "action=result_delivered",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=occurredAt,sideways",
                "sort=preset,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/external-api/audit?" + query, SERVICE_TOKEN);
            assertThat(response.getStatusCode()).as("GET /external-api/audit?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /external-api/audit?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/external-api/audit\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void scenarioChangeThroughManagementApiAppearsInExternalAudit() {
        ResponseEntity<String> login = loginOwner();
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String ownerCookie = "EMULATOR_OWNER_SESSION=" + sessionCookieValue(login);
        try {
            org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            headers.set(org.springframework.http.HttpHeaders.COOKIE, ownerCookie);
            headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
            ResponseEntity<String> changed = restTemplate.exchange("/management/api/scenario",
                    org.springframework.http.HttpMethod.PUT,
                    new HttpEntity<>("{\"scenario\":\"EXECUTION_FAILURE\"}", headers), String.class);
            assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);

            long auditId = jdbcTemplate.queryForObject(
                    "SELECT max(id) FROM external_audit WHERE action = 'SCENARIO_CHANGED'", Long.class);
            JsonNode page = getOk("/external-api/audit?action=SCENARIO_CHANGED&size=100");
            JsonNode entry = null;
            for (JsonNode row : page.get("content")) {
                if (row.get("auditId").asLong() == auditId) {
                    entry = row;
                }
            }
            assertThat(entry).as("запись реальной смены пресета видна в техническом аудите").isNotNull();
            assertThat(entry.get("actor").asText()).isEqualTo(OWNER_LOGIN);
            assertThat(entry.get("actorKind").asText()).isEqualTo("USER");
            assertThat(entry.get("action").asText()).isEqualTo("SCENARIO_CHANGED");
            assertThat(entry.get("scenario").asText()).isEqualTo("EXECUTION_FAILURE");
        } finally {
            org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
            headers.set(org.springframework.http.HttpHeaders.COOKIE, ownerCookie);
            headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
            restTemplate.exchange("/management/api/scenario", org.springframework.http.HttpMethod.PUT,
                    new HttpEntity<>("{\"scenario\":\"NORMAL\"}", headers), String.class);
        }
    }

    private void assertOrder(String query, String databaseOrder) {
        String url = "/external-api/audit?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<Long> actual = new ArrayList<>();
        getOk(url).get("content").findValues("auditId").forEach(node -> actual.add(node.asLong()));
        List<Long> expected = jdbcTemplate.queryForList("""
                SELECT a.id
                FROM external_audit a
                LEFT JOIN owner_account oa ON oa.id = a.actor_owner_account_id
                """ + databaseOrder + " LIMIT 100", Long.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }
}
