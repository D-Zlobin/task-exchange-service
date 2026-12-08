package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ограничения внешнего аудита: словари действий и авторов фиксируются V2,
 * ссылки RESULT_DELIVERED на результат и команду доставки — V4
 * (см. также V4ExternalAuditLinksTest).
 */
class V2ExternalAuditTest extends ResultsMigrationTestBase {

    @Test
    void userActionsRequireOwnerAndSystemDeliveriesHaveNoOwner() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        long operationId = insertOperation(taskId, UUID.randomUUID(), "ACCEPTED", null, "NORMAL");
        InsertedResult result = insertResult(taskId, operationId, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);
        long manualCommandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");
        long automaticCommandId = insertDeliveryCommand("AUTOMATIC", "[]", null, "NORMAL");

        insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "UNAVAILABLE", null, null);
        insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId, "UNAVAILABLE", null, result.seq(), null);
        insertAudit("RESULTS_RELEASED", "USER", ownerId, "UNAVAILABLE", null, null, manualCommandId);
        insertAudit("RESULT_DELIVERED", "SYSTEM", null, "NORMAL", null, result.seq(), automaticCommandId);

        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", null,
                "NORMAL", "UNAVAILABLE", null, null));
        assertSqlState("23514", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", ownerId,
                "NORMAL", null, result.seq(), automaticCommandId));
        assertSqlState("23514", () -> insertAudit("RESULT_DELIVERED", "USER", ownerId,
                "NORMAL", null, result.seq(), automaticCommandId));
        assertSqlState("23514", () -> insertAudit("RESULTS_RELEASED", "SYSTEM", null,
                "NORMAL", null, null, manualCommandId));
        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "MACHINE", ownerId,
                "NORMAL", "UNAVAILABLE", null, null));

        assertThat(countRows("external_audit")).isEqualTo(4);
    }

    @Test
    void scenarioChangedRecordsPresetSnapshotAndNewPreset() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "DELAYED_RESULT_10S", null, null);

        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT preset_at_action, preset_to FROM external_audit")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo("NORMAL");
            assertThat(rs.getString(2)).isEqualTo("DELAYED_RESULT_10S");
        }
    }

    @Test
    void scenarioChangedRequiresNewPresetAndOtherActionsForbidIt() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        long commandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");

        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId,
                "NORMAL", null, null, null));
        assertSqlState("23514", () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId,
                "NORMAL", "UNAVAILABLE", result.seq(), null));
        assertSqlState("23514", () -> insertAudit("RESULTS_RELEASED", "USER", ownerId,
                "NORMAL", "UNAVAILABLE", null, commandId));
        assertSqlState("23514", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null,
                "NORMAL", "UNAVAILABLE", result.seq(), commandId));
    }

    @Test
    void correctedResultCreatedAndDeliveredRequireResultLinkAndOthersForbidIt() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        long commandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");

        assertSqlState("23514", () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId,
                "NORMAL", null, null, null));
        assertSqlState("23514", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null,
                "NORMAL", null, null, commandId));
        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId,
                "NORMAL", "UNAVAILABLE", result.seq(), null));
        assertSqlState("23514", () -> insertAudit("RESULTS_RELEASED", "USER", ownerId,
                "NORMAL", null, result.seq(), commandId));
    }

    @Test
    void resultsReleasedAndDeliveredRequireCommandLinkAndOthersForbidIt() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", "NORMAL", "{}", null, null);

        assertSqlState("23514", () -> insertAudit("RESULTS_RELEASED", "USER", ownerId,
                "NORMAL", null, null, null));
        assertSqlState("23514", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null,
                "NORMAL", null, result.seq(), null));
        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId,
                "NORMAL", "UNAVAILABLE", null, 999_999L));
        assertSqlState("23514", () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId,
                "NORMAL", null, result.seq(), 999_999L));
    }

    @Test
    void vocabulariesAreFixed() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        assertSqlState("23514", () -> insertAudit("RESULT_CLOSED", "USER", ownerId,
                "NORMAL", null, null, null));
        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId,
                "CHAOS", "UNAVAILABLE", null, null));
        assertSqlState("23514", () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId,
                "NORMAL", "CHAOS", null, null));
    }

    @Test
    void foreignKeysAreEnforced() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        long commandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");

        assertSqlState("23503", () -> insertAudit("SCENARIO_CHANGED", "USER", 999_999L,
                "NORMAL", "UNAVAILABLE", null, null));
        assertSqlState("23503", () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId,
                "NORMAL", null, 999_999L, null));
        assertSqlState("23503", () -> insertAudit("RESULTS_RELEASED", "USER", ownerId,
                "NORMAL", null, null, 999_999L));
        assertSqlState("23503", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null,
                "NORMAL", null, 999_999L, commandId));
        assertSqlState("23503", () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null,
                "NORMAL", null, result.seq(), 999_999L));
        assertThat(countRows("external_audit")).isZero();
    }

    @Test
    void appendOnlyIsFixedAtSchemaLevelByRevokingUpdatesAndDeletes() throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT count(*) FROM information_schema.table_privileges"
                        + " WHERE table_schema = 'public' AND table_name = 'external_audit'"
                        + " AND privilege_type IN ('UPDATE', 'DELETE') AND grantee = 'PUBLIC'")) {
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getLong(1)).isZero();
            }
        }

        long ownerId = insertOwnerAccount("owner-1");
        insertAudit("SCENARIO_CHANGED", "USER", ownerId, "NORMAL", "UNAVAILABLE", null, null);
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT id, occurred_at, action FROM external_audit")) {
            rs.next();
            assertThat(rs.getString(3)).isEqualTo("SCENARIO_CHANGED");
        }
    }
}
