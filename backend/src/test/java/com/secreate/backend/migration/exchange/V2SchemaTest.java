package com.secreate.backend.migration.exchange;

import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Статическая часть профильных проверок V2: чистое применение к пустой PostgreSQL 16,
 * повторный validate/migrate без изменения checksum V2, типы uuid/timestamptz/bigint,
 * identity-суррогаты и последовательность receive_sequence, обязательность колонок,
 * внешние ключи только внутри схемы и ожидаемые индексы планировщика, реестров,
 * хронологии и отчётов (main-db §8).
 */
class V2SchemaTest extends ExchangeMigrationTestBase {

    @Test
    void v2AppliedAndValidateAndMigrateAgainKeepChecksum() {
        MigrationInfo v2 = appliedMigration("2");
        assertThat(v2.getState().isApplied()).isTrue();
        Integer checksumBefore = v2.getChecksum();
        assertThat(checksumBefore).isNotNull();

        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway().migrate().migrationsExecuted).isZero();
        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();

        assertThat(appliedMigration("2").getChecksum()).isEqualTo(checksumBefore);
    }

    private MigrationInfo appliedMigration(String version) {
        for (MigrationInfo info : flyway().info().all()) {
            if (version.equals(info.getVersion().toString())) {
                return info;
            }
        }
        throw new IllegalStateException("Migration " + version + " not found in flyway_schema_history");
    }

    @Test
    void identifierAndTimeColumnsUseUuidAndTimestamptz() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(columnType(c, "delivery_queue", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "delivery_queue", "next_attempt_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "delivery_queue", "last_error_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "delivery_queue", "updated_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "delivery_queue", "attempt_count")).isEqualTo("integer");

            assertThat(columnType(c, "manual_closures", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "manual_closures", "closed_by")).isEqualTo("uuid");
            assertThat(columnType(c, "manual_closures", "closed_at")).isEqualTo("timestamp with time zone");

            assertThat(columnType(c, "delivery_operations", "operation_id")).isEqualTo("uuid");
            assertThat(columnType(c, "delivery_operations", "correlation_id")).isEqualTo("uuid");
            assertThat(columnType(c, "delivery_operations", "sent_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "delivery_operations", "request_payload")).isEqualTo("jsonb");
            assertThat(columnType(c, "delivery_operations", "response_status")).isEqualTo("character varying(32)");

            assertThat(columnType(c, "received_results", "id")).isEqualTo("bigint");
            assertThat(columnType(c, "received_results", "result_id")).isEqualTo("uuid");
            assertThat(columnType(c, "received_results", "operation_id")).isEqualTo("uuid");
            assertThat(columnType(c, "received_results", "external_seq")).isEqualTo("bigint");
            assertThat(columnType(c, "received_results", "receive_sequence")).isEqualTo("bigint");
            assertThat(columnType(c, "received_results", "occurred_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "received_results", "received_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "received_results", "payload")).isEqualTo("jsonb");

            assertThat(columnType(c, "reconciliation_runs", "run_id")).isEqualTo("uuid");
            assertThat(columnType(c, "reconciliation_runs", "cursor_before")).isEqualTo("bigint");
            assertThat(columnType(c, "reconciliation_runs", "started_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "reconciliation_runs", "finished_at")).isEqualTo("timestamp with time zone");

            assertThat(columnType(c, "reconciliation_cursor", "id")).isEqualTo("smallint");
            assertThat(columnType(c, "reconciliation_cursor", "last_external_seq")).isEqualTo("bigint");

            assertThat(columnType(c, "reconciliation_findings", "id")).isEqualTo("bigint");
            assertThat(columnType(c, "tasks", "latest_received_result_id")).isEqualTo("bigint");
        }
    }

    @Test
    void surrogateKeysAreIdentityAndReceiveSequenceComesFromSequence() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(isIdentity(c, "received_results", "id")).isTrue();
            assertThat(isIdentity(c, "reconciliation_findings", "id")).isTrue();
            assertThat(isIdentity(c, "received_results", "receive_sequence")).isFalse();
            assertThat(columnDefault(c, "received_results", "receive_sequence"))
                    .contains("nextval").contains("receive_sequence_seq");
        }
    }

    @Test
    void mandatoryColumnsAreNotNull() throws Exception {
        try (Connection c = openConnection()) {
            for (String column : new String[]{"business_task_id", "exchange_state", "attempt_count", "updated_at"}) {
                assertThat(isNullable(c, "delivery_queue", column)).as("delivery_queue.%s", column).isFalse();
            }
            assertThat(isNullable(c, "delivery_queue", "next_attempt_at")).isTrue();
            assertThat(isNullable(c, "delivery_queue", "last_error_class")).isTrue();
            assertThat(isNullable(c, "delivery_queue", "last_error_at")).isTrue();

            for (String column : new String[]{"business_task_id", "reason", "reason_norm", "closed_by", "closed_at"}) {
                assertThat(isNullable(c, "manual_closures", column)).as("manual_closures.%s", column).isFalse();
            }

            for (String column : new String[]{"operation_id", "business_task_id", "attempt_no", "trigger",
                    "sent_at", "request_payload", "correlation_id"}) {
                assertThat(isNullable(c, "delivery_operations", column)).as("delivery_operations.%s", column).isFalse();
            }
            assertThat(isNullable(c, "delivery_operations", "operator_id")).isTrue();
            assertThat(isNullable(c, "delivery_operations", "response_status")).isTrue();
            assertThat(isNullable(c, "delivery_operations", "response_payload")).isTrue();
            assertThat(isNullable(c, "delivery_operations", "error_class")).isTrue();
            assertThat(isNullable(c, "delivery_operations", "error_detail")).isTrue();
            assertThat(isNullable(c, "delivery_operations", "duration_ms")).isTrue();

            for (String column : new String[]{"id", "result_id", "business_task_id", "result_origin", "external_seq",
                    "outcome", "occurred_at", "received_at", "receive_sequence", "source"}) {
                assertThat(isNullable(c, "received_results", column)).as("received_results.%s", column).isFalse();
            }
            assertThat(isNullable(c, "received_results", "operation_id")).isTrue();
            assertThat(isNullable(c, "received_results", "payload")).isTrue();
            assertThat(isNullable(c, "received_results", "error_message")).isTrue();
            assertThat(isNullable(c, "received_results", "correlation_id")).isTrue();
            assertThat(isNullable(c, "received_results", "reconciliation_run_id")).isTrue();

            for (String column : new String[]{"run_id", "mode", "started_at", "status", "cursor_before",
                    "cursor_after", "fetched_count", "inserted_count", "duplicate_count", "finding_count"}) {
                assertThat(isNullable(c, "reconciliation_runs", column)).as("reconciliation_runs.%s", column).isFalse();
            }
            assertThat(isNullable(c, "reconciliation_runs", "operator_id")).isTrue();
            assertThat(isNullable(c, "reconciliation_runs", "finished_at")).isTrue();
            assertThat(isNullable(c, "reconciliation_runs", "new_cursor")).isTrue();
            assertThat(isNullable(c, "reconciliation_runs", "error_message")).isTrue();

            for (String column : new String[]{"id", "last_external_seq", "updated_at"}) {
                assertThat(isNullable(c, "reconciliation_cursor", column)).as("reconciliation_cursor.%s", column).isFalse();
            }

            for (String column : new String[]{"id", "run_id", "type", "detail", "status"}) {
                assertThat(isNullable(c, "reconciliation_findings", column)).as("reconciliation_findings.%s", column).isFalse();
            }
            assertThat(isNullable(c, "reconciliation_findings", "business_task_id")).isTrue();
            assertThat(isNullable(c, "reconciliation_findings", "result_id")).isTrue();
            assertThat(isNullable(c, "reconciliation_findings", "external_seq")).isTrue();
            assertThat(isNullable(c, "reconciliation_findings", "resolved_by")).isTrue();
            assertThat(isNullable(c, "reconciliation_findings", "resolved_at")).isTrue();

            assertThat(isNullable(c, "tasks", "latest_received_result_id")).isTrue();
        }
    }

    @Test
    void foreignKeysPointOnlyInsideTheSchemaToContractTables() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(foreignKeys(c, "tasks")).containsExactlyInAnyOrder(
                    "tasks_initiator_fkey", "tasks_origin_fkey", "tasks_latest_received_result_fkey");
            assertThat(foreignKeys(c, "delivery_queue")).containsExactly("delivery_queue_task_fkey");
            assertThat(foreignKeys(c, "manual_closures")).containsExactlyInAnyOrder(
                    "manual_closures_task_fkey", "manual_closures_operator_fkey");
            assertThat(foreignKeys(c, "delivery_operations")).containsExactlyInAnyOrder(
                    "delivery_operations_task_fkey", "delivery_operations_operator_fkey");
            assertThat(foreignKeys(c, "received_results")).containsExactlyInAnyOrder(
                    "received_results_task_fkey", "received_results_run_fkey");
            assertThat(foreignKeys(c, "reconciliation_runs")).containsExactly("reconciliation_runs_operator_fkey");
            assertThat(foreignKeys(c, "reconciliation_cursor")).isEmpty();
            assertThat(foreignKeys(c, "reconciliation_findings")).containsExactlyInAnyOrder(
                    "reconciliation_findings_run_fkey", "reconciliation_findings_resolver_fkey");
        }
    }

    @Test
    void schedulerRegistryChronologyAndReportIndexesExist() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(indexNames(c, "delivery_queue")).contains(
                    "delivery_queue_pkey",
                    "delivery_queue_exchange_state_idx",
                    "delivery_queue_next_attempt_at_idx");
            assertThat(indexDef(c, "delivery_queue", "delivery_queue_exchange_state_idx"))
                    .contains("WHERE").contains("PENDING_SEND");
            assertThat(indexDef(c, "delivery_queue", "delivery_queue_next_attempt_at_idx"))
                    .contains("WHERE").contains("next_attempt_at IS NOT NULL");

            assertThat(indexNames(c, "manual_closures")).containsExactly("manual_closures_pkey");

            assertThat(indexNames(c, "delivery_operations")).contains(
                    "delivery_operations_pkey",
                    "delivery_operations_task_attempt_key",
                    "delivery_operations_correlation_id_idx");

            assertThat(indexNames(c, "received_results")).contains(
                    "received_results_pkey",
                    "received_results_receive_sequence_key",
                    "received_results_task_receive_sequence_key",
                    "received_results_result_id_idx",
                    "received_results_task_result_occurred_idx",
                    "received_results_received_at_idx");
            assertThat(indexDef(c, "received_results", "received_results_received_at_idx"))
                    .contains("WHERE").contains("outcome = 'SUCCESS'");

            assertThat(indexNames(c, "reconciliation_runs")).contains(
                    "reconciliation_runs_pkey", "reconciliation_runs_started_at_idx");
            assertThat(indexNames(c, "reconciliation_cursor")).containsExactly("reconciliation_cursor_pkey");
            assertThat(indexNames(c, "reconciliation_findings")).contains(
                    "reconciliation_findings_pkey",
                    "reconciliation_findings_run_id_idx",
                    "reconciliation_findings_status_idx");
        }
    }

    private String columnType(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT data_type, character_maximum_length FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                String dataType = rs.getString(1);
                long maxLength = rs.getLong(2);
                return rs.wasNull() ? dataType : dataType + "(" + maxLength + ")";
            }
        }
    }

    private boolean isNullable(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                return "YES".equals(rs.getString(1));
            }
        }
    }

    private boolean isIdentity(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT is_identity FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                return "YES".equals(rs.getString(1));
            }
        }
    }

    private String columnDefault(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT column_default FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("column %s.%s exists", table, column).isTrue();
                return rs.getString(1);
            }
        }
    }

    private Set<String> foreignKeys(Connection c, String table) throws SQLException {
        Set<String> names = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT constraint_name FROM information_schema.table_constraints "
                        + "WHERE table_schema = 'public' AND table_name = ? AND constraint_type = 'FOREIGN KEY'")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private Set<String> indexNames(Connection c, String table) throws SQLException {
        Set<String> names = new LinkedHashSet<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }

    private String indexDef(Connection c, String table, String indexName) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = ? AND indexname = ?")) {
            ps.setString(1, table);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("index %s on %s exists", indexName, table).isTrue();
                return rs.getString(1);
            }
        }
    }
}
