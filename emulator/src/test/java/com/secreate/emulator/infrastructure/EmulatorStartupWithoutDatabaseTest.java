package com.secreate.emulator.infrastructure;

import com.secreate.emulator.EmulatorApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class EmulatorStartupWithoutDatabaseTest {

    @Test
    void applicationDoesNotStartAsReadyWithoutOwnDatabase() {
        RuntimeException failure = catchThrowableOfType(() -> new SpringApplicationBuilder(EmulatorApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "EMULATOR_DB_URL=jdbc:postgresql://127.0.0.1:59999/secreate_emulator",
                        "EMULATOR_DB_USERNAME=secreate",
                        "EMULATOR_DB_PASSWORD=secreate")
                .run(), RuntimeException.class);

        assertThat(failure).isNotNull();
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        assertThat(root.getMessage()).containsIgnoringCase("refused");
    }
}
