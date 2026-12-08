package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /external-api/state: активный пресет из scenario_state и независимые
 * счётчики — фактические COUNT по журналам эмулятора (задания, операции,
 * исполнения, ожидающие доставки результаты). Чтение не зависит от основного
 * backend (в тестах он не запущен) и не изменяет журналы.
 */
class ExternalStateApiTest extends ExternalReadOnlyApiTestBase {

    @Test
    void stateReflectsActivePresetAndRealJournalCounts() {
        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 9, 0, 0, 0, ZoneOffset.UTC);
        long taskId = insertTask(UUID.randomUUID(), "Сводка-A", "EXECUTION_SUCCEEDED", base);
        long operationId = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED", base.plusMinutes(1), null);
        insertExecution(taskId, operationId, base.plusMinutes(1), base.plusMinutes(2), "SUCCESS");
        insertResult(UUID.randomUUID(), taskId, operationId, "SUCCESS", "DELIVERED",
                base.plusMinutes(2), base.plusMinutes(2));
        insertResult(UUID.randomUUID(), taskId, operationId, "SUCCESS", "PENDING",
                base.plusMinutes(3), base.plusMinutes(3));

        JsonNode state = getOk("/external-api/state");

        String activePreset = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
        assertThat(state.get("activeScenario").asText()).isEqualTo(activePreset);
        assertThat(state.get("tasksReceived").asLong())
                .isEqualTo(jdbcTemplate.queryForObject("SELECT count(*) FROM external_task", Long.class));
        assertThat(state.get("operationsReceived").asLong())
                .isEqualTo(jdbcTemplate.queryForObject("SELECT count(*) FROM incoming_operation", Long.class));
        assertThat(state.get("executionsCompleted").asLong())
                .isEqualTo(jdbcTemplate.queryForObject("SELECT count(*) FROM execution", Long.class));
        assertThat(state.get("resultsPendingDelivery").asLong())
                .isEqualTo(jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM result WHERE delivery_status <> 'DELIVERED'", Long.class));
        assertThat(state.properties()).extracting(java.util.Map.Entry::getKey)
                .containsExactlyInAnyOrder("activeScenario", "tasksReceived", "operationsReceived",
                        "executionsCompleted", "resultsPendingDelivery");
    }

    @Test
    void countersGrowWithJournalInserts() {
        long tasksBefore = getOk("/external-api/state").get("tasksReceived").asLong();
        long operationsBefore = getOk("/external-api/state").get("operationsReceived").asLong();

        OffsetDateTime base = OffsetDateTime.of(2026, 12, 8, 10, 0, 0, 0, ZoneOffset.UTC);
        long taskId = insertTask(UUID.randomUUID(), "Сводка-B", "ACCEPTED", base);
        insertOperation(UUID.randomUUID(), taskId, "TEMPORARY_ERROR", base.plusMinutes(1), null);

        JsonNode state = getOk("/external-api/state");
        assertThat(state.get("tasksReceived").asLong()).isEqualTo(tasksBefore + 1);
        assertThat(state.get("operationsReceived").asLong()).isEqualTo(operationsBefore + 1);
    }

    @Test
    void repeatedReadsReturnIdenticalStateAndChangeNothing() {
        String first = getOk("/external-api/state").toString();
        long tasks = tableCount("external_task");
        long operations = tableCount("incoming_operation");
        long executions = tableCount("execution");
        long results = tableCount("result");
        long audit = tableCount("external_audit");

        assertThat(getOk("/external-api/state").toString()).isEqualTo(first);
        assertThat(tableCount("external_task")).isEqualTo(tasks);
        assertThat(tableCount("incoming_operation")).isEqualTo(operations);
        assertThat(tableCount("execution")).isEqualTo(executions);
        assertThat(tableCount("result")).isEqualTo(results);
        assertThat(tableCount("external_audit")).isEqualTo(audit);
    }
}
