package com.secreate.emulator.management.read;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /management/api/state: активный пресет из singleton scenario_state и
 * независимые счётчики, сверенные с фактическими COUNT журналов. Счётчик
 * ожидающих результатов считает только не-доставленные записи журнала result
 * по фактическому delivery_status (включая PENDING, SCHEDULED_DELAY, HELD).
 */
class ManagementStateApiTest extends ManagementReadTestSupport {

    @Test
    void stateMatchesIndependentJournalCounts() {
        long taskId = insertTask(UUID.randomUUID(), "Сводка-задание", "EXECUTION_SUCCEEDED",
                OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC));
        long firstOperation = insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 1, 10, 1, 0, 0, ZoneOffset.UTC), null);
        insertOperation(UUID.randomUUID(), taskId, "ACCEPTED",
                OffsetDateTime.of(2026, 12, 1, 10, 2, 0, 0, ZoneOffset.UTC), UUID.randomUUID());
        insertExecution(taskId, firstOperation,
                OffsetDateTime.of(2026, 12, 1, 10, 1, 1, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 1, 10, 1, 2, 0, ZoneOffset.UTC), "SUCCESS");
        insertResult(UUID.randomUUID(), taskId, firstOperation, "SUCCESS", "PENDING",
                OffsetDateTime.of(2026, 12, 1, 10, 1, 2, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 1, 10, 1, 3, 0, ZoneOffset.UTC));
        insertResult(UUID.randomUUID(), taskId, firstOperation, "SUCCESS", "SCHEDULED_DELAY",
                OffsetDateTime.of(2026, 12, 1, 10, 2, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 1, 10, 2, 1, 0, ZoneOffset.UTC));
        insertResult(UUID.randomUUID(), taskId, firstOperation, "FAILURE", "HELD",
                OffsetDateTime.of(2026, 12, 1, 10, 3, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 1, 10, 3, 1, 0, ZoneOffset.UTC));
        insertResult(UUID.randomUUID(), taskId, firstOperation, "SUCCESS", "DELIVERED",
                OffsetDateTime.of(2026, 12, 1, 10, 4, 0, 0, ZoneOffset.UTC),
                OffsetDateTime.of(2026, 12, 1, 10, 4, 1, 0, ZoneOffset.UTC));

        JsonNode state = getOk("/management/api/state");

        assertThat(state.properties())
                .extracting(java.util.Map.Entry::getKey)
                .containsExactlyInAnyOrder("activeScenario", "tasksReceived", "operationsReceived",
                        "executionsCompleted", "resultsPendingDelivery");
        assertThat(state.get("activeScenario").asText())
                .isEqualTo(jdbcTemplate.queryForObject(
                        "SELECT active_preset FROM scenario_state WHERE id = 1", String.class));
        assertThat(state.get("tasksReceived").asLong()).isEqualTo(tableCount("external_task"));
        assertThat(state.get("operationsReceived").asLong()).isEqualTo(tableCount("incoming_operation"));
        assertThat(state.get("executionsCompleted").asLong()).isEqualTo(tableCount("execution"));
        assertThat(state.get("resultsPendingDelivery").asLong())
                .as("ожидают доставки только записи журнала result без фактической доставки")
                .isEqualTo(tableCount("result") - tableCount("result WHERE delivery_status = 'DELIVERED'"))
                .isLessThan(tableCount("result"));
    }

    @Test
    void repeatedReadsAndOtherReadsDoNotChangeSnapshotOrCounts() {
        String first = getOk("/management/api/state").toString();

        getOk("/management/api/tasks");
        getOk("/management/api/operations");
        getOk("/management/api/executions");
        String second = getOk("/management/api/state").toString();

        assertThat(second).isEqualTo(first);
        assertThat(getOk("/management/api/state").get("tasksReceived").asLong())
                .isEqualTo(tableCount("external_task"));
        assertThat(getOk("/management/api/state").get("operationsReceived").asLong())
                .isEqualTo(tableCount("incoming_operation"));
        assertThat(getOk("/management/api/state").get("executionsCompleted").asLong())
                .isEqualTo(tableCount("execution"));
        assertThat(getOk("/management/api/state").get("resultsPendingDelivery").asLong())
                .isEqualTo(tableCount("result WHERE delivery_status <> 'DELIVERED'"));
    }
}
