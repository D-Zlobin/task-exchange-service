package com.secreate.backend.migration.history;

import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Чистое применение цепочки V1…V6 к пустой PostgreSQL 16 и повторные
 * validate/migrate без изменения checksum.
 */
class V3MigrationTest extends HistoryMigrationTestBase {

    @Test
    void v1V2V3V4V5V6AppliedInOrder() {
        List<String> appliedVersions = new ArrayList<>();
        for (MigrationInfo info : flyway().info().all()) {
            if (info.getState().isApplied()) {
                appliedVersions.add(info.getVersion().toString());
            }
        }
        assertThat(appliedVersions).containsExactly("1", "2", "3", "4", "5", "6", "7");
    }

    @Test
    void v3AppliedAndValidateAndMigrateAgainKeepChecksum() {
        MigrationInfo v3 = appliedVersion("3");
        assertThat(v3.getState().isApplied()).isTrue();
        Integer checksumBefore = v3.getChecksum();
        assertThat(checksumBefore).isNotNull();

        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway().migrate().migrationsExecuted).isZero();
        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();

        assertThat(appliedVersion("3").getChecksum()).isEqualTo(checksumBefore);
    }

    private MigrationInfo appliedVersion(String version) {
        for (MigrationInfo info : flyway().info().all()) {
            if (version.equals(info.getVersion().toString())) {
                return info;
            }
        }
        throw new IllegalStateException("V" + version + " not found in flyway_schema_history");
    }

    @Test
    void ownedTablesExist() throws Exception {
        try (Connection c = openConnection()) {
            for (String table : new String[]{"action_keys", "inbound_errors", "inbound_error_attempts", "task_history"}) {
                assertThat(tableExists(c, table)).as("table %s exists", table).isTrue();
            }
        }
    }

    private boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
