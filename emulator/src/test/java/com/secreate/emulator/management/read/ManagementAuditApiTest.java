package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-04-10 read-only внешнего аудита консоли владельца
 * (GET /management/api/audit) против реальной PostgreSQL: записи с автором,
 * временем, пресетом и ссылками на результаты соответствуют таблице
 * external_audit (тот же журнал, что читает технический контур), фильтр по
 * действию, контрактные сортировки, zero-based пагинация, отказ анонимным и
 * чужим сессиям, отсутствие изменяющих операций. Данные общего контейнера
 * изолируются сверкой с прямыми SQL-запросами и выборкой по идентификаторам
 * записей.
 */
class ManagementAuditApiTest extends ManagementReadTestSupport {

    @Test
    void entriesExposeActorPresetAndResultLinks() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 12, 0, 0, 0, ZoneOffset.UTC);
        long ownerId = ownerAccountId();
        long taskId = insertTask(UUID.randomUUID(), "Аудит консоли", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(1), null);
        UUID executionResultId = UUID.randomUUID();
        long executionSeq = insertResult(executionResultId, taskId, operationPk, "SUCCESS", "DELIVERED",
                base.plusMinutes(2), base.plusMinutes(2));
        UUID correctedResultId = UUID.randomUUID();
        long correctedSeq = insertCorrectedResultRow(correctedResultId, taskId, "SUCCESS",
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
        long automaticCommandId = insertCommand("AUTOMATIC", "[]", null, "NORMAL");
        long deliveredAuditId = insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL",
                null, executionSeq, automaticCommandId, "{\"resultSeq\":" + executionSeq + "}",
                base.plusMinutes(7));

        // Выборка новейших записей: фикстуры теста — последние в общем журнале.
        JsonNode page = getOk("/management/api/audit?size=100&sort=auditId,desc");
        Map<Long, JsonNode> byId = new HashMap<>();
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
        assertThat(release.get("action").asText()).isEqualTo("RESULTS_RELEASED");
        List<String> released = new ArrayList<>();
        release.get("resultIds").forEach(node -> released.add(node.asText()));
        assertThat(released).as("порядок и намеренный дубль команды сохраняются")
                .containsExactly(correctedResultId.toString(), executionResultId.toString(),
                        correctedResultId.toString());

        JsonNode delivered = byId.get(deliveredAuditId);
        assertThat(delivered.get("actor").asText()).isEqualTo("SYSTEM");
        assertThat(delivered.get("actorKind").asText()).isEqualTo("SYSTEM");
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
        JsonNode page = getOk("/management/api/audit?size=100&sort=auditId,asc");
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
        long ownerId = ownerAccountId();
        insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "EXECUTION_FAILURE",
                null, null, null, OffsetDateTime.now(ZoneOffset.UTC));

        JsonNode page = getOk("/management/api/audit?action=SCENARIO_CHANGED&size=100");
        long expected = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_audit WHERE action = 'SCENARIO_CHANGED'", Long.class);
        assertThat(page.get("totalElements").asLong()).isEqualTo(expected);
        for (JsonNode row : page.get("content")) {
            assertThat(row.get("action").asText()).isEqualTo("SCENARIO_CHANGED");
            assertThat(row.get("actorKind").asText()).isEqualTo("USER");
            assertThat(row.get("scenario").isNull()).isFalse();
        }
    }

    @Test
    void contractSortsMatchDatabaseOrder() {
        assertOrder("sort=occurredAt,asc", "ORDER BY a.occurred_at ASC, a.id ASC");
        assertOrder("sort=occurredAt,desc", "ORDER BY a.occurred_at DESC, a.id DESC");
        assertOrder("sort=auditId,asc", "ORDER BY a.id ASC, a.id ASC");
        assertOrder("sort=actor,asc", "ORDER BY COALESCE(oa.login, 'SYSTEM') ASC, a.id ASC");
        assertOrder("", "ORDER BY a.occurred_at DESC, a.id DESC");
    }

    @Test
    void paginationIsZeroBased() {
        int size = 2;
        long total = jdbcTemplate.queryForObject("SELECT count(*) FROM external_audit", Long.class);
        int totalPages = Math.toIntExact(Math.ceilDiv(total, (long) size));

        JsonNode first = getOk("/management/api/audit?size=" + size + "&page=0&sort=auditId,asc");
        assertThat(first.get("page").asInt()).isZero();
        assertThat(first.get("size").asInt()).isEqualTo(size);
        assertThat(first.get("totalElements").asLong()).isEqualTo(total);
        assertThat(first.get("totalPages").asInt()).isEqualTo(totalPages);

        List<Long> ordered = new ArrayList<>();
        for (int page = 0; page < totalPages; page++) {
            for (JsonNode row : getOk("/management/api/audit?size=" + size + "&page=" + page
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
                "action=corrected_result_created",
                "page=-1",
                "size=0",
                "size=101",
                "size=abc",
                "sort=occurredAt,sideways",
                "sort=preset,desc");

        for (String query : queries) {
            ResponseEntity<String> response = get("/management/api/audit?" + query, ownerCookie());
            assertThat(response.getStatusCode()).as("GET /management/api/audit?" + query)
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).as("GET /management/api/audit?" + query)
                    .contains("\"status\":400")
                    .contains("\"code\":\"VALIDATION_ERROR\"")
                    .contains("\"path\":\"/management/api/audit\"");
            assertNoStackTrace(response.getBody());
        }
    }

    @Test
    void anonymousAndInternalCookieAreRejected() {
        ResponseEntity<String> anonymous = get("/management/api/audit", null);
        assertThat(anonymous.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(anonymous.getBody())
                .contains("\"status\":401")
                .contains("\"code\":\"UNAUTHORIZED\"")
                .contains("\"path\":\"/management/api/audit\"");
        assertNoStackTrace(anonymous.getBody());

        ResponseEntity<String> internal = get("/management/api/audit", "SECREATE_SESSION=internal-session-id");
        assertThat(internal.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertNoStackTrace(internal.getBody());
    }

    @Test
    void mutatingMethodsAreNotAllowedAndChangeNothing() {
        String cookie = ownerCookie();
        long auditBefore = tableCount("external_audit");
        long resultsBefore = tableCount("result");
        // Журналы результатов и аудита read-only: изменяющих операций на путях нет.
        for (String path : List.of("/management/api/audit", "/management/api/results")) {
            for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE,
                    HttpMethod.PATCH)) {
                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.COOKIE, cookie);
                headers.setContentType(MediaType.APPLICATION_JSON);
                ResponseEntity<String> response = restTemplate.exchange(path, method,
                        new HttpEntity<>("{}", headers), String.class);
                assertThat(response.getStatusCode())
                        .as("%s %s не должен выполняться", method, path)
                        .isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
            }
        }
        assertThat(tableCount("external_audit")).isEqualTo(auditBefore);
        assertThat(tableCount("result")).isEqualTo(resultsBefore);
    }

    @Test
    void correctedResultCreationAppearsInOwnerAudit() throws Exception {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 9, 10, 0, 0, 0, ZoneOffset.UTC);
        long taskId = insertTask(UUID.randomUUID(), "Создание и аудит", "EXECUTION_SUCCEEDED", base);
        long operationPk = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(1), null);
        insertExecution(taskId, operationPk, base.plusMinutes(2), base.plusMinutes(2), "SUCCESS");
        String businessTaskId = jdbcTemplate.queryForObject(
                "SELECT business_task_id::text FROM external_task WHERE id = ?", String.class, taskId);

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, ownerCookie());
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", "audit-link-" + UUID.randomUUID());
        ResponseEntity<String> created = restTemplate.postForEntity(
                "/management/api/tasks/" + businessTaskId + "/results",
                new HttpEntity<>("{\"outcome\":\"SUCCESS\",\"payload\":{\"corrected\":true},"
                        + "\"occurredAt\":\"2026-12-09T08:00:00Z\"}", headers),
                String.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String resultId = objectMapper.readTree(created.getBody()).get("resultId").asText();

        long auditId = jdbcTemplate.queryForObject("""
                        SELECT max(id) FROM external_audit WHERE action = 'CORRECTED_RESULT_CREATED'
                        """,
                Long.class);
        JsonNode page = getOk("/management/api/audit?action=CORRECTED_RESULT_CREATED&size=100");
        JsonNode entry = null;
        for (JsonNode row : page.get("content")) {
            if (row.get("auditId").asLong() == auditId) {
                entry = row;
            }
        }
        assertThat(entry).as("запись реального создания видна в аудите консоли").isNotNull();
        assertThat(entry.get("actor").asText()).isEqualTo(OWNER_LOGIN);
        assertThat(entry.get("actorKind").asText()).isEqualTo("USER");
        assertThat(entry.get("scenario").isNull()).isTrue();
        assertThat(entry.get("resultIds")).hasSize(1);
        assertThat(entry.get("resultIds").get(0).asText()).isEqualTo(resultId);
    }

    // --- helpers ---

    private void assertOrder(String query, String databaseOrder) {
        String url = "/management/api/audit?" + (query.isEmpty() ? "" : query + "&") + "size=100";
        List<Long> actual = new ArrayList<>();
        getOk(url).get("content").findValues("auditId").forEach(node -> actual.add(node.asLong()));
        List<Long> expected = jdbcTemplate.queryForList("""
                SELECT a.id
                FROM external_audit a
                LEFT JOIN owner_account oa ON oa.id = a.actor_owner_account_id
                """ + databaseOrder + " LIMIT 100", Long.class);
        assertThat(actual).as("сортировка %s", query).isEqualTo(expected);
    }

    private long ownerAccountId() {
        return jdbcTemplate.queryForObject("SELECT id FROM owner_account WHERE login = 'owner'", Long.class);
    }

    private long insertCorrectedResultRow(UUID resultId, long taskId, String outcome,
                                          OffsetDateTime occurredAt, OffsetDateTime createdAt) {
        String payload = "SUCCESS".equals(outcome) ? "{\"corrected\":true}" : null;
        String errorMessage = "FAILURE".equals(outcome) ? "Исправленная ошибка" : null;
        return jdbcTemplate.queryForObject("""
                        INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload,
                                            error_message, occurred_at, created_at, created_under_preset,
                                            created_by_owner_account_id, delivery_mode, delivery_status,
                                            scheduled_delivery_at)
                        VALUES (?, ?, NULL, 'CORRECTED', ?, ?::jsonb, ?, ?, ?, 'NORMAL', ?, 'AUTOMATIC', 'PENDING',
                                NULL)
                        RETURNING seq
                        """,
                Long.class, resultId, taskId, outcome, payload, errorMessage, occurredAt, createdAt,
                ownerAccountId());
    }

    private long insertCommand(String kind, String orderedIdsJson, Long ownerAccountId, String preset) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO delivery_command (kind, ordered_result_ids, created_at,
                                                      created_by_owner_account_id, preset_at_command)
                        VALUES (?, ?::jsonb, now(), ?, ?)
                        RETURNING id
                        """,
                Long.class, kind, orderedIdsJson, ownerAccountId, preset);
    }

    /** Запись аудита с явным временем; ссылки подчиняются CHECK схемы V4. */
    private long insertAudit(String action, String actorKind, Long ownerAccountId, String presetAtAction,
                             String presetTo, Long resultSeq, Long commandId, String detailsJson,
                             OffsetDateTime occurredAt) {
        return jdbcTemplate.queryForObject("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, preset_to, result_seq, delivery_command_id,
                                                    details)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                        RETURNING id
                        """,
                Long.class, occurredAt, action, actorKind, ownerAccountId, presetAtAction, presetTo,
                resultSeq, commandId, detailsJson);
    }
}