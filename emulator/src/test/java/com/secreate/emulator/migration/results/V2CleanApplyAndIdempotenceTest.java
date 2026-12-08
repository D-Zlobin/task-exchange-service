package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class V2CleanApplyAndIdempotenceTest extends ResultsMigrationTestBase {

    @Test
    void cleanDatabaseReceivesAllMigrationsAndAllTables() throws Exception {
        var applied = db.flyway().info().applied();
        assertThat(applied).hasSize(4);
        assertThat(applied[0].getVersion().toString()).isEqualTo("1");
        assertThat(applied[0].getDescription()).isEqualTo("create owner tasks operations and executions");
        assertThat(applied[1].getVersion().toString()).isEqualTo("2");
        assertThat(applied[1].getDescription()).isEqualTo("create results delivery scenario keys and audit");
        assertThat(applied[2].getVersion().toString()).isEqualTo("3");
        assertThat(applied[2].getDescription()).isEqualTo("seed demo owner");
        assertThat(applied[3].getVersion().toString()).isEqualTo("4");
        assertThat(applied[3].getDescription()).isEqualTo("extend external audit links");

        assertThat(baseTableNames()).containsExactlyInAnyOrder(
                "owner_account", "external_task", "incoming_operation", "execution",
                "result", "delivery_command", "delivery_attempt",
                "scenario_state", "idempotency_key", "external_audit");
        assertThat(countRows("scenario_state")).isEqualTo(1);
    }

    @Test
    void repeatedValidateAndMigrateDoNotChangeChecksum() throws Exception {
        int checksumV1Before = appliedChecksum("1");
        int checksumV2Before = appliedChecksum("2");
        db.flyway().validate();

        var secondRun = db.flyway().migrate();
        assertThat(secondRun.migrationsExecuted).isZero();
        assertThat(db.flyway().info().pending()).isEmpty();

        db.flyway().validate();
        assertThat(appliedChecksum("1")).isEqualTo(checksumV1Before);
        assertThat(appliedChecksum("2")).isEqualTo(checksumV2Before);
    }

    @Test
    void expectedIndexesForReconciliationJournalsDeliveriesKeysAndAuditExist() throws Exception {
        List<String> indexes = new ArrayList<>();
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertThat(indexes).contains(
                "result_pkey",
                "result_result_id_uq",
                "result_task_seq_idx",
                "result_scheduled_delivery_idx",
                "result_delivery_status_idx",
                "result_created_at_idx",
                "delivery_command_pkey",
                "delivery_command_created_at_idx",
                "delivery_command_owner_created_idx",
                "delivery_attempt_pkey",
                "delivery_attempt_command_position_uq",
                "delivery_attempt_result_seq_idx",
                "delivery_attempt_status_started_idx",
                "delivery_attempt_started_at_idx",
                "scenario_state_pkey",
                "idempotency_key_pkey",
                "idempotency_key_endpoint_owner_key_uq",
                "external_audit_pkey",
                "external_audit_occurred_at_idx",
                "external_audit_actor_occurred_idx",
                "external_audit_action_occurred_idx");
    }

    @Test
    void scheduledDeliveryIndexIsPartialForAutomaticDelayedResults() throws Exception {
        String indexDef = indexDef("result_scheduled_delivery_idx");
        assertThat(indexDef).contains("scheduled_delivery_at");
        assertThat(indexDef).contains("WHERE");
        assertThat(indexDef).contains("delivery_mode");
        assertThat(indexDef).contains("delivery_status");
    }

    @Test
    void columnTypesMatchContract() throws Exception {
        assertThat(columnDataType("result", "seq")).isEqualTo("bigint");
        assertThat(columnIsIdentity("result", "seq")).isTrue();
        assertThat(columnDataType("result", "result_id")).isEqualTo("uuid");
        assertThat(columnDataType("result", "payload")).isEqualTo("jsonb");
        assertThat(columnDataType("result", "occurred_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("result", "created_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("result", "scheduled_delivery_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("result", "correlation_id")).isEqualTo("uuid");

        assertThat(columnDataType("delivery_command", "ordered_result_ids")).isEqualTo("jsonb");
        assertThat(columnDataType("delivery_attempt", "result_seq")).isEqualTo("bigint");
        assertThat(columnDataType("delivery_attempt", "correlation_id")).isEqualTo("uuid");

        assertThat(columnDataType("scenario_state", "id")).isEqualTo("smallint");

        assertThat(columnDataType("idempotency_key", "key")).isEqualTo("character varying");
        assertThat(columnDataType("idempotency_key", "response_snapshot")).isEqualTo("jsonb");

        assertThat(columnDataType("external_audit", "occurred_at")).isEqualTo("timestamp with time zone");
        assertThat(columnDataType("external_audit", "details")).isEqualTo("jsonb");
    }

    private static int appliedChecksum(String version) throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT checksum FROM flyway_schema_history WHERE version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static List<String> baseTableNames() throws Exception {
        List<String> tables = new ArrayList<>();
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name FROM information_schema.tables"
                             + " WHERE table_schema = 'public' AND table_type = 'BASE TABLE'"
                             + " AND table_name <> 'flyway_schema_history'")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    private static String indexDef(String indexName) throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND indexname = ?")) {
            ps.setString(1, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    static String columnDataType(String table, String column) throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT data_type FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    static boolean columnIsIdentity(String table, String column) throws Exception {
        try (var ps = db.connection().prepareStatement(
                "SELECT is_identity FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return "YES".equals(rs.getString(1));
            }
        }
    }
}
