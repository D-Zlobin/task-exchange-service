package com.secreate.emulator.migration.regression;

import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Активный пресет эмулятора — singleton: ровно одна строка scenario_state,
 * сидированная миграцией значением NORMAL, смена пресета не добавляет строк,
 * пресет вне списка восьми запрещён.
 */
class ScenarioStateSingletonTest extends RegressionTestBase {

    @Test
    void presetIsSeededAsSingleNormalRow() throws Exception {
        migrateFullChain();

        assertThat(countRows(connection, "scenario_state")).isEqualTo(1);
        assertThat(activePresetOfRowOne()).isEqualTo("NORMAL");
    }

    @Test
    void secondRowIsRejectedBySingletonCheck() throws Exception {
        migrateFullChain();

        expectSqlState(SQLSTATE_CHECK_VIOLATION, this::insertSecondRow);
        assertThat(countRows(connection, "scenario_state")).isEqualTo(1);
    }

    @Test
    void presetChangeKeepsExactlyOneRow() throws Exception {
        migrateFullChain();
        long ownerId = insertOwnerAccount(connection, "preset-owner");

        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE scenario_state SET active_preset = 'DELAYED_RESULT_10S', updated_at = now(), "
                        + "updated_by_owner_account_id = ? WHERE id = 1")) {
            ps.setLong(1, ownerId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(countRows(connection, "scenario_state")).isEqualTo(1);
        assertThat(activePresetOfRowOne()).isEqualTo("DELAYED_RESULT_10S");
    }

    @Test
    void presetOutsideEnumIsRejected() throws Exception {
        migrateFullChain();

        expectSqlState(SQLSTATE_CHECK_VIOLATION, () -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "UPDATE scenario_state SET active_preset = 'BOGUS' WHERE id = 1")) {
                ps.executeUpdate();
            }
        });
        assertThat(activePresetOfRowOne()).isEqualTo("NORMAL");
    }

    private void insertSecondRow() throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO scenario_state (id, active_preset, updated_at) VALUES (2, 'NORMAL', now())")) {
            ps.executeUpdate();
        }
    }

    private String activePresetOfRowOne() throws Exception {
        try (var statement = connection.createStatement();
             var rs = statement.executeQuery("SELECT active_preset FROM scenario_state WHERE id = 1")) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }
}
