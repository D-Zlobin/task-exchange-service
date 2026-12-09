package com.secreate.backend.regression.unit.results;

import com.secreate.backend.integration.results.ResultMessageValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Модульная проверка UTC-правила времени результата (WP-06-01): occurredAt без
 * явного смещения трактуется как UTC, а явное смещение сохраняется без потери
 * мгновения времени (docs/spec/02-domain-rules.md §"Основные данные": фактическое
 * received_at фиксируется приложением; occurred_at — время внешнего события).
 */
class ResultMessageUtcUnitTest {

    private final ResultMessageValidator validator = new ResultMessageValidator();

    private static String bodyWithOccurredAt(String occurredAt) {
        return "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"ok\":true},"
                + "\"occurredAt\":\"" + occurredAt + "\",\"sequence\":3}";
    }

    @Test
    @DisplayName("S06-WP06-01-25: occurredAt без смещения трактуется как UTC, смещение +03:00 сохраняется")
    void offsetLessDateTimeIsUtcAndExplicitOffsetIsPreserved() {
        ResultMessageValidator.ValidationOutcome utcZoned =
                validator.validate(bodyWithOccurredAt("2026-12-08T10:15:30Z"));
        assertThat(utcZoned.valid()).isTrue();
        assertThat(utcZoned.message().occurredAt().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(utcZoned.message().occurredAt().toInstant().toString())
                .isEqualTo("2026-12-08T10:15:30Z");

        ResultMessageValidator.ValidationOutcome offsetLess =
                validator.validate(bodyWithOccurredAt("2026-12-08T10:15:30"));
        assertThat(offsetLess.valid()).isTrue();
        assertThat(offsetLess.message().occurredAt().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(offsetLess.message().occurredAt().toInstant().toString())
                .isEqualTo("2026-12-08T10:15:30Z");

        ResultMessageValidator.ValidationOutcome shifted =
                validator.validate(bodyWithOccurredAt("2026-12-08T13:15:30+03:00"));
        assertThat(shifted.valid()).isTrue();
        assertThat(shifted.message().occurredAt().getOffset()).isEqualTo(ZoneOffset.of("+03:00"));
        assertThat(shifted.message().occurredAt().toInstant().toString())
                .isEqualTo("2026-12-08T10:15:30Z");

        assertThat(offsetLess.message().occurredAt().toInstant())
                .isEqualTo(shifted.message().occurredAt().toInstant())
                .isEqualTo(utcZoned.message().occurredAt().toInstant());
    }
}
