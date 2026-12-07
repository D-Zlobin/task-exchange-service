package com.secreate.backend.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Курсор сверки основной БД — однострочный singleton: вторая строка запрещена
 * CHECK-ограничением, значение курсора можно обновлять, не добавляя записей.
 */
class ReconciliationCursorSingletonTest extends RegressionTestBase {

    @Test
    void cursorStartsEmptyAsSingleRowTable() throws Exception {
        migrateFullChain();

        assertThat(countRows(connection, "reconciliation_cursor")).isZero();
    }

    @Test
    void onlyRowWithIdOneIsAccepted() throws Exception {
        migrateFullChain();
        insertCursorRow(1, 42);

        assertThat(countRows(connection, "reconciliation_cursor")).isEqualTo(1);
        expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> insertCursorRow(2, 43));
        assertThat(countRows(connection, "reconciliation_cursor")).isEqualTo(1);
    }

    @Test
    void cursorValueCanAdvanceWithoutExtraRows() throws Exception {
        migrateFullChain();
        insertCursorRow(1, 0);

        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE reconciliation_cursor SET last_external_seq = 100500, updated_at = now() WHERE id = 1")) {
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(countRows(connection, "reconciliation_cursor")).isEqualTo(1);
        try (var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT last_external_seq FROM reconciliation_cursor WHERE id = 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).isEqualTo(100500L);
        }
    }

    private void insertCursorRow(int id, long lastExternalSeq) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO reconciliation_cursor (id, last_external_seq, updated_at) VALUES (?, ?, now())")) {
            ps.setInt(1, id);
            ps.setLong(2, lastExternalSeq);
            ps.executeUpdate();
        }
    }
}
