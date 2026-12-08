package com.secreate.emulator.management.release;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

/**
 * Команда ручной доставки результатов: упорядоченный список resultId.
 * Порядок элементов задаёт порядок доставки; повтор одного идентификатора
 * внутри команды допустим и воспроизводит дубль (additionalProperties: false).
 */
@JsonIgnoreProperties(ignoreUnknown = false)
public record ReleaseResultsRequest(
        @NotEmpty(message = "resultIds обязателен и должен содержать хотя бы один идентификатор")
        List<@NotNull(message = "resultIds не должен содержать null") UUID> resultIds) {
}
