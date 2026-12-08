package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Канонические представления команды создания исправленного результата:
 * стабильный хэш канонизированного тела запроса (тот же ключ с другим телом —
 * конфликт идемпотентности). occurredAt нормализуется к UTC, чтобы один и тот
 * же момент времени с разными смещениями считался одним телом.
 */
final class CorrectedResultSupport {

    private CorrectedResultSupport() {
    }

    static String canonicalRequestJson(ObjectMapper objectMapper, UUID businessTaskId, String outcome,
                                       JsonNode payload, String errorMessage, OffsetDateTime occurredAtUtc) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("businessTaskId", businessTaskId.toString());
        request.put("outcome", outcome);
        if (payload == null) {
            request.putNull("payload");
        } else {
            request.set("payload", payload);
        }
        if (errorMessage == null) {
            request.putNull("errorMessage");
        } else {
            request.put("errorMessage", errorMessage);
        }
        request.put("occurredAt", occurredAtUtc.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        return request.toString();
    }

    static OffsetDateTime toUtc(OffsetDateTime occurredAt) {
        return occurredAt.withOffsetSameInstant(ZoneOffset.UTC);
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 недоступен", exception);
        }
    }
}