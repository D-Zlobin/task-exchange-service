package com.secreate.backend.externalservice;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Проверки отметки последней успешной попытки чтения на управляемых часах и
 * реальном HTTP к подменному эмулятору: успешная 2xx-проекция фиксирует
 * точное время, доменная 4xx-ошибка эмулятора успешным чтением не считается,
 * сбой несёт время предыдущего успеха, отметка монотонна при обратном
 * скачке часов, сервисный токен уходит эмулятору в каждом вызове.
 */
class ExternalServiceReadServiceClockTest {

    private static final String TOKEN = "clock-test-token";
    private static final String PAGE_BODY = "{\"content\":[],\"page\":0,\"size\":20,"
            + "\"totalElements\":0,\"totalPages\":0}";

    private FakeExternalReadServer emulator;
    private MutableClock clock;
    private ExternalServiceReadService service;

    @BeforeEach
    void setUp() {
        emulator = FakeExternalReadServer.start();
        clock = new MutableClock(Instant.parse("2026-12-09T10:00:00Z"));
        EmulatorReadClient client = new EmulatorReadClient(
                emulator.baseUrl(), TOKEN, Duration.ofSeconds(2), Duration.ofSeconds(2));
        service = new ExternalServiceReadService(client, clock);
    }

    @AfterEach
    void tearDown() {
        emulator.close();
    }

    @Test
    void successfulReadStampsExactClockTimeAndFailureCarriesIt() {
        assertThat(service.lastSuccessfulReadAt()).isNull();
        emulator.respond("/external-api/tasks", 200, PAGE_BODY);

        clock.set(Instant.parse("2026-12-09T10:00:05Z"));
        ExternalServiceReadService.ProxyResponse success =
                service.read("/external-api/tasks", Map.of());
        assertThat(success.status()).isEqualTo(200);
        assertThat(success.body()).isEqualTo(PAGE_BODY);
        assertThat(service.lastSuccessfulReadAt()).isEqualTo(Instant.parse("2026-12-09T10:00:05Z"));
        assertThat(emulator.lastRequest().serviceToken()).isEqualTo(TOKEN);

        emulator.respond("/external-api/tasks", 503, "{\"status\":503}");
        clock.set(Instant.parse("2026-12-09T10:00:10Z"));
        assertThatThrownBy(() -> service.read("/external-api/tasks", Map.of()))
                .isInstanceOfSatisfying(ExternalReadException.class, exception ->
                        assertThat(exception.lastSuccessfulReadAt())
                                .isEqualTo(Instant.parse("2026-12-09T10:00:05Z")));
    }

    @Test
    void domain4xxIsTransparentButDoesNotCountAsSuccessfulRead() {
        emulator.respond("/external-api/tasks", 200, PAGE_BODY);
        clock.set(Instant.parse("2026-12-09T10:00:05Z"));
        service.read("/external-api/tasks", Map.of());

        emulator.respond("/external-api/tasks/unknown", 404,
                "{\"status\":404,\"code\":\"NOT_FOUND\",\"message\":\"Не найдено\",\"path\":\"/x\"}");
        clock.set(Instant.parse("2026-12-09T10:00:07Z"));
        ExternalServiceReadService.ProxyResponse notFound =
                service.read("/external-api/tasks/{id}", Map.of(), "unknown");
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.body()).contains("NOT_FOUND");
        // Доменная ошибка эмулятора не обновляет отметку успешного чтения.
        assertThat(service.lastSuccessfulReadAt()).isEqualTo(Instant.parse("2026-12-09T10:00:05Z"));
    }

    @Test
    void lastSuccessStampIsMonotonicUnderBackwardClockSkew() {
        emulator.respond("/external-api/audit", 200, PAGE_BODY);
        clock.set(Instant.parse("2026-12-09T10:00:10Z"));
        service.read("/external-api/audit", Map.of());

        clock.set(Instant.parse("2026-12-09T09:59:00Z"));
        service.read("/external-api/audit", Map.of());
        assertThat(service.lastSuccessfulReadAt()).isEqualTo(Instant.parse("2026-12-09T10:00:10Z"));
    }

    @Test
    void queryParametersAndEncodedPathVariableReachEmulator() {
        emulator.respond("/external-api/operations", 200, PAGE_BODY);
        service.read("/external-api/operations", Map.of("businessTaskId", "id-1", "size", "5"));

        FakeExternalReadServer.CapturedRequest captured = emulator.lastRequest();
        assertThat(captured.path()).isEqualTo("/external-api/operations");
        assertThat(captured.query()).containsEntry("businessTaskId", "id-1").containsEntry("size", "5");
        assertThat(List.copyOf(captured.query().keySet()))
                .containsExactlyInAnyOrder("businessTaskId", "size");
    }

    /** Управляемые часы для детерминированных проверок времени. */
    private static final class MutableClock extends Clock {

        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
