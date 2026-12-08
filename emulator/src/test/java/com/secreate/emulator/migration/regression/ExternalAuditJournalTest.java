package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Append-only внешний аудит эмулятора: записи ссылаются на результаты, команды
 * и владельца из групп V1–V2, пользовательские и системные действия различены
 * CHECK-ограничениями.
 */
class ExternalAuditJournalTest extends RegressionTestBase {

    @Test
    void auditRowsReferenceResultsCommandsAndOwnerAcrossGroups() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "audit-owner");
        long taskId = insertExternalTask(connection, UUID.randomUUID(), "EXECUTION_SUCCEEDED");
        long operationId = insertIncomingOperation(connection, taskId, UUID.randomUUID(), "ACCEPTED");
        long resultSeq = insertSuccessResult(taskId, operationId);
        long commandId = insertManualCommand(ownerId);
        long automaticCommandId = insertAutomaticCommand();

        insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId, resultSeq, null);
        insertAudit("RESULTS_RELEASED", "USER", ownerId, null, commandId);
        // V4: фактическая доставка (SYSTEM) ссылается на результат и команду.
        insertAudit("RESULT_DELIVERED", "SYSTEM", null, resultSeq, automaticCommandId);

        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertAudit("CORRECTED_RESULT_CREATED", "USER", ownerId, 999_999L, null));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertAudit("RESULTS_RELEASED", "USER", ownerId, null, 999_999L));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertAudit("RESULTS_RELEASED", "USER", 999_999L, null, commandId));
        expectSqlState(SQLSTATE_FOREIGN_KEY_VIOLATION,
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", null, 999_999L, automaticCommandId));
        assertThat(countRows(connection, "external_audit")).isEqualTo(3);
    }

    @Test
    void userAndSystemActionsAreSeparatedByChecks() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "audit-actor");

        // Пользователь не может числиться автором фактической доставки.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertAudit("RESULT_DELIVERED", "USER", ownerId, null, null));
        // Система не может числиться автором ручного действия.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertAudit("RESULTS_RELEASED", "SYSTEM", null, null, null));
        // USER-запись обязана иметь владельца, SYSTEM — не иметь.
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertAudit("SCENARIO_CHANGED", "USER", null, null, null));
        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertAudit("RESULT_DELIVERED", "SYSTEM", ownerId, null, null));
    }

    @Test
    void scenarioChangeRequiresTargetPreset() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "audit-preset");

        expectSqlState(SQLSTATE_CHECK_VIOLATION,
                () -> insertAudit("SCENARIO_CHANGED", "USER", ownerId, null, null));

        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id, "
                        + "preset_at_action, preset_to) VALUES (now(), 'SCENARIO_CHANGED', 'USER', ?, 'NORMAL', "
                        + "'EXECUTION_FAILURE')")) {
            ps.setLong(1, ownerId);
            ps.executeUpdate();
        }
    }

    private long insertSuccessResult(long taskId, long operationId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO result (result_id, task_id, origin_operation_id, source, outcome, payload, occurred_at, "
                        + "created_at, created_under_preset, delivery_mode, delivery_status) "
                        + "VALUES (?, ?, ?, 'EXECUTION', 'SUCCESS', '{}'::jsonb, now(), now(), 'NORMAL', "
                        + "'AUTOMATIC', 'DELIVERED') RETURNING seq")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setLong(2, taskId);
            ps.setLong(3, operationId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private long insertManualCommand(long ownerId) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_command (kind, ordered_result_ids, created_at, created_by_owner_account_id, "
                        + "preset_at_command) VALUES ('MANUAL', '[]'::jsonb, now(), ?, 'NORMAL') RETURNING id")) {
            ps.setLong(1, ownerId);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private long insertAutomaticCommand() throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO delivery_command (kind, ordered_result_ids, created_at, created_by_owner_account_id, "
                        + "preset_at_command) VALUES ('AUTOMATIC', '[]'::jsonb, now(), NULL, 'NORMAL') RETURNING id")) {
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private void insertAudit(String action, String actorKind, Long ownerId, Long resultSeq, Long commandId)
            throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id, preset_at_action, "
                        + "result_seq, delivery_command_id) VALUES (now(), ?, ?, ?, 'NORMAL', ?, ?)")) {
            ps.setString(1, action);
            ps.setString(2, actorKind);
            ps.setObject(3, ownerId);
            ps.setObject(4, resultSeq);
            ps.setObject(5, commandId);
            ps.executeUpdate();
        }
    }
}
