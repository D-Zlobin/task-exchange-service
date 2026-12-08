package com.secreate.emulator.management.release;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Канонические представления команды release: упорядоченный JSON-массив
 * resultId и стабильный хэш канонизированного тела запроса (тот же ключ с
 * другим телом — конфликт идемпотентности).
 */
final class ReleaseResultsSupport {

    private ReleaseResultsSupport() {
    }

    static String toOrderedIdsJson(ObjectMapper objectMapper, List<UUID> orderedResultIds) {
        ArrayNode array = objectMapper.createArrayNode();
        orderedResultIds.forEach(id -> array.add(id.toString()));
        return array.toString();
    }

    static String canonicalRequestJson(ObjectMapper objectMapper, List<UUID> orderedResultIds) {
        ObjectNode request = objectMapper.createObjectNode();
        ArrayNode resultIds = request.putArray("resultIds");
        orderedResultIds.forEach(id -> resultIds.add(id.toString()));
        return request.toString();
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
