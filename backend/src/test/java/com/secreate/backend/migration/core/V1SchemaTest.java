package com.secreate.backend.migration.core;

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
 * Статическая часть профильных проверок V1: чистое применение к пустой PostgreSQL 16,
 * повторный validate/migrate без изменения checksum, типы uuid/timestamptz,
 * обязательность колонок, внешние ключи и ожидаемые индексы реестров.
 */
class V1SchemaTest extends MigrationTestBase {

    @Test
    void v1AppliedAndValidateAndMigrateAgainKeepChecksum() {
        MigrationInfo v1 = appliedV1();
        assertThat(v1.getState().isApplied()).isTrue();
        Integer checksumBefore = v1.getChecksum();
        assertThat(checksumBefore).isNotNull();

        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();
        assertThat(flyway().migrate().migrationsExecuted).isZero();
        assertThat(flyway().validateWithResult().validationSuccessful).isTrue();

        assertThat(appliedV1().getChecksum()).isEqualTo(checksumBefore);
    }

    private MigrationInfo appliedV1() {
        for (MigrationInfo info : flyway().info().all()) {
            if ("1".equals(info.getVersion().toString())) {
                return info;
            }
        }
        throw new IllegalStateException("V1 not found in flyway_schema_history");
    }

    @Test
    void identifierAndTimeColumnsUseUuidAndTimestamptz() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(columnType(c, "users", "id")).isEqualTo("uuid");
            assertThat(columnType(c, "users", "created_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "users", "last_login_at")).isEqualTo("timestamp with time zone");

            assertThat(columnType(c, "tasks", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "tasks", "initiator_id")).isEqualTo("uuid");
            assertThat(columnType(c, "tasks", "origin_business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "tasks", "accepted_at")).isEqualTo("timestamp with time zone");
            assertThat(columnType(c, "tasks", "created_at")).isEqualTo("timestamp with time zone");

            assertThat(columnType(c, "creation_keys", "initiator_id")).isEqualTo("uuid");
            assertThat(columnType(c, "creation_keys", "business_task_id")).isEqualTo("uuid");
            assertThat(columnType(c, "creation_keys", "request_hash")).isEqualTo("character(64)");
            assertThat(columnType(c, "creation_keys", "created_at")).isEqualTo("timestamp with time zone");
        }
    }

    @Test
    void mandatoryColumnsAreNotNull() throws Exception {
        try (Connection c = openConnection()) {
            for (String column : new String[]{"login", "password_hash", "role", "display_name", "active", "created_at"}) {
                assertThat(isNullable(c, "users", column)).as("users.%s", column).isFalse();
            }
            assertThat(isNullable(c, "users", "last_login_at")).isTrue();

            for (String column : new String[]{"business_task_id", "initiator_id", "title", "description", "created_at"}) {
                assertThat(isNullable(c, "tasks", column)).as("tasks.%s", column).isFalse();
            }
            assertThat(isNullable(c, "tasks", "origin_business_task_id")).isTrue();
            assertThat(isNullable(c, "tasks", "accepted_at")).isTrue();

            for (String column : new String[]{"initiator_id", "idempotency_key", "request_hash", "business_task_id", "created_at"}) {
                assertThat(isNullable(c, "creation_keys", column)).as("creation_keys.%s", column).isFalse();
            }
        }
    }

    @Test
    void foreignKeysPointInsideTheSchema() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(foreignKeys(c, "tasks"))
                    .containsExactlyInAnyOrder("tasks_initiator_fkey", "tasks_origin_fkey");
            assertThat(foreignKeys(c, "creation_keys"))
                    .containsExactlyInAnyOrder("creation_keys_initiator_fkey", "creation_keys_task_fkey");
        }
    }

    @Test
    void registryIndexesFromModelExist() throws Exception {
        try (Connection c = openConnection()) {
            assertThat(pgTrgmEnabled(c)).isTrue();
            assertThat(indexNames(c, "users")).contains("users_login_key");
            assertThat(indexNames(c, "tasks")).contains(
                    "tasks_pkey",
                    "tasks_initiator_created_at_idx",
                    "tasks_origin_idx",
                    "tasks_title_trgm_idx",
                    "tasks_description_trgm_idx");
            assertThat(indexNames(c, "creation_keys"))
                    .contains("creation_keys_pkey", "creation_keys_business_task_id_key");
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

    private boolean pgTrgmEnabled(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm'");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }
}
