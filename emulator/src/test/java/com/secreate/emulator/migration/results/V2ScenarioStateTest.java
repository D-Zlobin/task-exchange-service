package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;

import static org.assertj.core.api.Assertions.assertThat;

class V2ScenarioStateTest extends ResultsMigrationTestBase {

    @Test
    void exactlyOneActivePresetRowExistsWithNormalByDefault() throws Exception {
        assertThat(countRows("scenario_state")).isEqualTo(1);
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT id, active_preset FROM scenario_state WHERE id = 1")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
            assertThat(rs.getString(2)).isEqualTo("NORMAL");
        }
    }

    @Test
    void secondRowIsRejectedBySingleRowCheck() throws Exception {
        assertSqlState("23514", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO scenario_state (id, active_preset, updated_at)"
                        + " VALUES (2, 'NORMAL', now())");
            }
        });
        assertSqlState("23505", () -> {
            try (var statement = db.connection().createStatement()) {
                statement.execute("INSERT INTO scenario_state (id, active_preset, updated_at)"
                        + " VALUES (1, 'UNAVAILABLE', now())");
            }
        });
        assertThat(countRows("scenario_state")).isEqualTo(1);
    }

    @Test
    void allEightFixedPresetsAreAcceptedAndAnythingElseRejected() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        String[] presets = {"NORMAL", "UNAVAILABLE", "THREE_TEMPORARY_FAILURES", "LOST_RESPONSE_AFTER_EXECUTION",
                "PERMANENT_CONTENT_REJECTION", "EXECUTION_FAILURE", "DELAYED_RESULT_10S", "MANUAL_RESULT_DELIVERY"};
        for (String preset : presets) {
            updateScenario(preset, ownerId);
            assertThat(activePreset()).isEqualTo(preset);
        }

        assertSqlState("23514", () -> updateScenario("CHAOS", ownerId));
        assertSqlState("23514", () -> updateScenario("normal", ownerId));
        assertSqlState("23503", () -> updateScenario("NORMAL", 999_999L));
    }

    @Test
    void updatedByOwnerIsOptionalButValidated() throws Exception {
        updateScenario("EXECUTION_FAILURE", null);
        assertThat(activePreset()).isEqualTo("EXECUTION_FAILURE");

        long ownerId = insertOwnerAccount("owner-1");
        updateScenario("DELAYED_RESULT_10S", ownerId);
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT updated_by_owner_account_id FROM scenario_state WHERE id = 1")) {
            rs.next();
            assertThat(rs.getLong(1)).isEqualTo(ownerId);
        }
    }

    private static String activePreset() throws Exception {
        try (var statement = db.connection().createStatement();
             ResultSet rs = statement.executeQuery("SELECT active_preset FROM scenario_state WHERE id = 1")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
