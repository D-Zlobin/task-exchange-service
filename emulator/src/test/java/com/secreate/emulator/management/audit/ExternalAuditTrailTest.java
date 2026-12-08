package com.secreate.emulator.management.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.callback.CallbackTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Профильные проверки WP-04-05 единого обработчика внешнего аудита против
 * реальной PostgreSQL: смена пресета, ручной release и его идемпотентный
 * повтор, неуспешная команда по существующему правилу ключа, автоматическая
 * доставка и готовый метод создания исправленного результата (WP-04-10).
 * Каждая запись содержит реального автора (владелец или SYSTEM), время,
 * снапшот активного пресета и ссылки на результат/команду; журнал только
 * пополняется — прошлые записи не переписываются.
 */
class ExternalAuditTrailTest extends CallbackTestBase {

    @Autowired
    private ExternalAuditJournal auditJournal;

    @Test
    void scenarioChangeWritesAuditWithAuthorTimeAndPresetChain() {
        String cookie = ownerCookie();

        putScenario(cookie, "EXECUTION_FAILURE");
        putScenario(cookie, "UNAVAILABLE");

        List<Map<String, Object>> rows = auditRows("SCENARIO_CHANGED");
        assertThat(rows).hasSize(2);

        Long ownerId = ownerId();
        Map<String, Object> first = rows.get(0);
        assertThat(first.get("actor_kind")).isEqualTo("USER");
        assertThat(first.get("actor_owner_account_id")).isEqualTo(ownerId);
        assertThat(first.get("preset_at_action")).isEqualTo("NORMAL");
        assertThat(first.get("preset_to")).isEqualTo("EXECUTION_FAILURE");
        assertThat(first.get("occurred_at")).isNotNull();
        assertThat(first.get("result_seq")).isNull();
        assertThat(first.get("delivery_command_id")).isNull();
        assertThat(first.get("details")).isNull();

        Map<String, Object> second = rows.get(1);
        assertThat(second.get("actor_owner_account_id")).isEqualTo(ownerId);
        assertThat(second.get("preset_at_action")).isEqualTo("EXECUTION_FAILURE");
        assertThat(second.get("preset_to")).isEqualTo("UNAVAILABLE");
        assertThat(occurredAt(second)).isAfterOrEqualTo(occurredAt(first));
    }

    @Test
    void manualReleaseWritesSingleLinkedAuditAndIdempotentReplayAddsNothing() throws Exception {
        long seqA = manualResult();
        long seqB = manualResult();
        String a = resultResultId(seqA);
        String b = resultResultId(seqB);
        String cookie = ownerCookie();
        String key = "audit-release-" + UUID.randomUUID();
        String body = "{\"resultIds\":[\"" + a + "\",\"" + b + "\",\"" + a + "\"]}";

        ResponseEntity<String> response = release(cookie, key, body);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        awaitUntil("доставка команды release", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seqA)) && "DELIVERED".equals(deliveryStatus(seqB)));

        List<Map<String, Object>> rows = auditRows("RESULTS_RELEASED");
        assertThat(rows).hasSize(1);
        Map<String, Object> audit = rows.get(0);
        long commandId = ((Number) audit.get("delivery_command_id")).longValue();
        assertThat(audit.get("actor_kind")).isEqualTo("USER");
        assertThat(audit.get("actor_owner_account_id")).isEqualTo(ownerId());
        assertThat(audit.get("preset_at_action")).isEqualTo("NORMAL");
        assertThat(audit.get("occurred_at")).isNotNull();
        assertThat(audit.get("result_seq")).isNull();
        assertThat(objectMapper.readTree(audit.get("details").toString()))
                .isEqualTo(objectMapper.readTree("{\"resultIds\":[\"" + a + "\",\"" + b + "\",\"" + a + "\"]}"));

        Map<String, Object> command = jdbcTemplate.queryForMap(
                "SELECT * FROM delivery_command WHERE id = ?", commandId);
        assertThat(command.get("kind")).isEqualTo("MANUAL");
        assertThat(command.get("created_by_owner_account_id")).isEqualTo(ownerId());
        // Ручная доставка не создаёт RESULT_DELIVERED: авторство фиксирует RESULTS_RELEASED.
        assertThat(auditRows("RESULT_DELIVERED")).isEmpty();

        long auditCountBefore = auditCount();
        ResponseEntity<String> replay = release(cookie, key, body);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody()).isEqualTo(response.getBody());
        // Повтор идемпотентного release: ни второго бизнес-действия, ни ложного аудита.
        assertThat(auditCount()).isEqualTo(auditCountBefore);
        assertThat(auditRows("RESULTS_RELEASED")).hasSize(1);
        assertThat(countRows("delivery_command")).isEqualTo(1);
    }

    @Test
    void failedReleaseKeepsCommandAuditAndRetryFollowsExistingKeyRule() {
        long seq = manualResult();
        String id = resultResultId(seq);
        String cookie = ownerCookie();
        String key = "audit-release-" + UUID.randomUUID();
        String body = "{\"resultIds\":[\"" + id + "\"]}";
        RECEIVER.respondStatus(503);

        ResponseEntity<String> unavailable = release(cookie, key, body);
        assertThat(unavailable.getStatusCode().value()).isEqualTo(502);
        // Команда создана и зафиксирована аудитом, ключ не расходован.
        assertThat(auditRows("RESULTS_RELEASED")).hasSize(1);
        assertThat(countRows("idempotency_key")).isZero();

        RECEIVER.respondStatus(202);
        ResponseEntity<String> recovered = release(cookie, key, body);
        assertThat(recovered.getStatusCode().value()).isEqualTo(200);
        awaitUntil("доставка после восстановления", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)));

        // Существующее правило ключа: повтор после неуспеха — новая команда со своей записью аудита.
        List<Map<String, Object>> rows = auditRows("RESULTS_RELEASED");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("delivery_command_id")).isNotEqualTo(rows.get(1).get("delivery_command_id"));
        assertThat(countRows("delivery_command")).isEqualTo(2);
    }

    @Test
    void automaticDeliveryWritesSystemAuditWithResultAndCommandLinks() {
        SubmittedTask task = submitTask();

        awaitUntil("автоматическая доставка", Duration.ofSeconds(10), () ->
                !auditRows("RESULT_DELIVERED").isEmpty());

        long seq = jdbcTemplate.queryForObject("""
                        SELECT r.seq FROM result r JOIN external_task t ON t.id = r.task_id
                        WHERE t.business_task_id = ?
                        """,
                Long.class, task.businessTaskId());
        List<Map<String, Object>> rows = auditRows("RESULT_DELIVERED");
        assertThat(rows).hasSize(1);
        Map<String, Object> audit = rows.get(0);
        assertThat(audit.get("actor_kind")).isEqualTo("SYSTEM");
        assertThat(audit.get("actor_owner_account_id")).isNull();
        assertThat(audit.get("preset_at_action")).isEqualTo("NORMAL");
        assertThat(audit.get("preset_to")).isNull();
        assertThat(audit.get("occurred_at")).isNotNull();
        assertThat(((Number) audit.get("result_seq")).longValue()).isEqualTo(seq);

        long commandId = ((Number) audit.get("delivery_command_id")).longValue();
        Map<String, Object> command = jdbcTemplate.queryForMap(
                "SELECT * FROM delivery_command WHERE id = ?", commandId);
        assertThat(command.get("kind")).isEqualTo("AUTOMATIC");
        assertThat(command.get("created_by_owner_account_id")).isNull();
        // Ссылка аудита совпадает с командой успешной попытки доставки.
        Long attemptCommandId = jdbcTemplate.queryForObject(
                "SELECT delivery_command_id FROM delivery_attempt WHERE result_seq = ? AND status = 'SUCCESS'",
                Long.class, seq);
        assertThat(commandId).isEqualTo(attemptCommandId);
    }

    @Test
    void correctedResultCreatedMethodIsReadyForWp0410() {
        long seq = manualResult();

        auditJournal.recordCorrectedResultCreated(ownerId(), "MANUAL_RESULT_DELIVERY", seq);

        List<Map<String, Object>> rows = auditRows("CORRECTED_RESULT_CREATED");
        assertThat(rows).hasSize(1);
        Map<String, Object> audit = rows.get(0);
        assertThat(audit.get("actor_kind")).isEqualTo("USER");
        assertThat(audit.get("actor_owner_account_id")).isEqualTo(ownerId());
        assertThat(audit.get("preset_at_action")).isEqualTo("MANUAL_RESULT_DELIVERY");
        assertThat(audit.get("occurred_at")).isNotNull();
        assertThat(((Number) audit.get("result_seq")).longValue()).isEqualTo(seq);
        assertThat(audit.get("delivery_command_id")).isNull();

        // Ссылка на несуществующий результат отклоняется ограничениями БД.
        assertThatExceptionOfType(DataIntegrityViolationException.class)
                .isThrownBy(() -> auditJournal.recordCorrectedResultCreated(ownerId(), "NORMAL", 999_999L));
    }

    @Test
    void earlierAuditRowsAreNeverRewrittenByLaterActions() {
        String cookie = ownerCookie();
        putScenario(cookie, "EXECUTION_FAILURE");
        Map<String, Object> snapshot = auditRows("SCENARIO_CHANGED").get(0);

        putScenario(cookie, "NORMAL");
        manualResult();
        submitTask();
        awaitUntil("автоматическая доставка", Duration.ofSeconds(10), () ->
                !auditRows("RESULT_DELIVERED").isEmpty());

        Map<String, Object> reread = jdbcTemplate.queryForMap(
                "SELECT * FROM external_audit WHERE id = ?", snapshot.get("id"));
        assertThat(reread).isEqualTo(snapshot);
        assertThat(auditRows("SCENARIO_CHANGED")).hasSize(2);
    }

    // --- helpers ---

    private List<Map<String, Object>> auditRows(String action) {
        return jdbcTemplate.queryForList("SELECT * FROM external_audit WHERE action = ? ORDER BY id", action);
    }

    private long auditCount() {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM external_audit", Long.class);
        return count == null ? 0 : count;
    }

    private long countRows(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    private Long ownerId() {
        return jdbcTemplate.queryForObject("SELECT id FROM owner_account WHERE login = 'owner'", Long.class);
    }

    private static java.time.Instant occurredAt(Map<String, Object> row) {
        Object value = row.get("occurred_at");
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }
        return ((OffsetDateTime) value).toInstant();
    }

    private long manualResult() {
        return insertResult(UUID.randomUUID(), "SUCCESS", "MANUAL", "PENDING", "MANUAL_RESULT_DELIVERY");
    }

    private String deliveryStatus(long seq) {
        return jdbcTemplate.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                String.class, seq);
    }

    private void putScenario(String cookie, String preset) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> response = restTemplate.exchange("/management/api/scenario", HttpMethod.PUT,
                new HttpEntity<>("{\"scenario\":\"" + preset + "\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).as("смена пресета на %s", preset).isEqualTo(200);
    }

    private ResponseEntity<String> release(String cookie, String key, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set("Idempotency-Key", key);
        return restTemplate.postForEntity("/management/api/results/release",
                new HttpEntity<>(body, headers), String.class);
    }

    private String ownerCookie() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> login = restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>("{\"login\":\"owner\",\"password\":\"owner-password\"}", headers), String.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = login.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith("EMULATOR_OWNER_SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет cookie сессии владельца"));
        return cookie.substring(0, cookie.indexOf(';'));
    }
}
