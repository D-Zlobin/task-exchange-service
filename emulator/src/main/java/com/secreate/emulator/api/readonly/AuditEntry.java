package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Запись внешнего аудита (контракт AuditEntry): ручные действия владельца
 * (actorKind USER, actor — логин владельца) и автоматические доставки
 * результатов (actorKind SYSTEM, actor — «SYSTEM»). scenario заполнен только
 * для SCENARIO_CHANGED (новый пресет); resultIds — ссылки на созданные или
 * доставленные действием результаты и опускается, когда действие не связано
 * с результатами. Журнал только для чтения.
 */
public record AuditEntry(
        long auditId,
        OffsetDateTime occurredAt,
        String actor,
        String actorKind,
        String action,
        String scenario,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<UUID> resultIds) {
}
