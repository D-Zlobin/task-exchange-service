package com.secreate.emulator.migration.core;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class V1CleanApplyAndIdempotenceTest extends MigrationTestBase {

    @Test
    void cleanDatabaseReceivesExactlyOneMigrationAndFourTables() throws Exception {
        var applied = db.flyway().info().applied();
        assertThat(applied).hasSize(1);
        assertThat(applied[0].getVersion().toString()).isEqualTo("1");
        assertThat(applied[0].getDescription()).isEqualTo("create owner tasks operations and executions");

        assertThat(baseTableNames()).containsExactlyInAnyOrder(
                "owner_account", "external_task", "incoming_operation", "execution");
        assertThat(countRows("owner_account")).isZero();
    }

    @Test
    void repeatedValidateAndMigrateDoNotChangeChecksum() throws Exception {
        int checksumBefore = appliedChecksum();
        db.flyway().validate();

        var secondRun = db.flyway().migrate();
        assertThat(secondRun.migrationsExecuted).isZero();
        assertThat(db.flyway().info().pending()).isEmpty();

        db.flyway().validate();
        assertThat(appliedChecksum()).isEqualTo(checksumBefore);
    }

    @Test
    void expectedIndexesForJournalsAndFiltersExist() throws Exception {
        List<String> indexes = new ArrayList<>();
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertThat(indexes).contains(
                "owner_account_login_uq",
                "external_task_business_task_id_uq",
                "external_task_status_idx",
                "external_task_created_at_idx",
                "external_task_latest_result_seq_idx",
                "incoming_operation_operation_id_uq",
                "incoming_operation_task_received_idx",
                "incoming_operation_received_at_idx",
                "incoming_operation_outcome_received_idx",
                "execution_task_id_uq",
                "execution_completed_at_idx");
    }

    @Test
    void surrogateKeysAreIdentityBigint() throws Exception {
        assertThat(columnDataType("owner_account", "id")).isEqualTo("bigint");
        assertThat(columnIsIdentity("owner_account", "id")).isTrue();
        assertThat(columnIsIdentity("external_task", "id")).isTrue();
        assertThat(columnIsIdentity("incoming_operation", "id")).isTrue();
        assertThat(columnIsIdentity("execution", "id")).isTrue();
    }

    private static int appliedChecksum() throws Exception {
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT checksum FROM flyway_schema_history WHERE version = '1'")) {
            rs.next();
            return rs.getInt(1);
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

    private static String columnDataType(String table, String column) throws Exception {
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

    private static boolean columnIsIdentity(String table, String column) throws Exception {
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
