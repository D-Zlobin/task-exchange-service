package com.secreate.backend.infrastructure;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Конфигурация основного backend ссылается только на собственную БД:
 * никаких переменных EMULATOR_DB_* и host emulator-db ни в одном профиле.
 */
class BackendConfigurationIsolationTests {

    private static final List<String> CONFIG_FILES = List.of(
            "application.yml", "application-local.yml", "application-docker.yml");

    @Test
    void configurationDoesNotReferenceEmulatorDatabase() {
        for (String file : CONFIG_FILES) {
            String content = readResource("/" + file);
            assertThat(content)
                    .as("%s не должен ссылаться на БД эмулятора", file)
                    .doesNotContain("EMULATOR_DB", "emulator-db");
        }
    }

    @Test
    void profilesAreBoundToMainDatabaseEnvironment() {
        assertThat(readResource("/application-local.yml"))
                .contains("${MAIN_DB_URL:jdbc:postgresql://localhost:5432/secreate_main}")
                .contains("${MAIN_DB_USERNAME:secreate}")
                .contains("${MAIN_DB_PASSWORD:secreate}");
        assertThat(readResource("/application-docker.yml"))
                .contains("${MAIN_DB_URL}")
                .contains("${MAIN_DB_USERNAME}")
                .contains("${MAIN_DB_PASSWORD}");
    }

    private String readResource(String name) {
        try (var stream = getClass().getResourceAsStream(name)) {
            assertThat(stream).as("ресурс %s существует", name).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
