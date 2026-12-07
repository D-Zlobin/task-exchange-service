package com.secreate.emulator.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class EmulatorConfigIsolationTest {

    @Test
    void configurationReferencesOnlyEmulatorDatabaseVariables() throws IOException {
        String application = classpathResource("application.yml");
        String local = classpathResource("application-local.yml");
        String docker = classpathResource("application-docker.yml");

        assertThat(application)
                .contains("EMULATOR_DB_URL")
                .contains("EMULATOR_DB_USERNAME")
                .contains("EMULATOR_DB_PASSWORD")
                .contains("jdbc:postgresql://localhost:5433/secreate_emulator");
        assertThat(local)
                .contains("static-locations")
                .contains("management-ui/dist");
        assertThat(docker)
                .contains("static-locations")
                .contains("/app/console")
                .contains("emulator-db:5432");
        assertThat(application + local + docker)
                .doesNotContain("MAIN_DB")
                .doesNotContain("main-db");
    }

    @Test
    void emulatorModuleDoesNotDependOnMainBackend() throws IOException {
        String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        assertThat(pom).doesNotContain("<artifactId>backend</artifactId>");
    }

    private static String classpathResource(String name) throws IOException {
        try (InputStream in = new ClassPathResource(name).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
