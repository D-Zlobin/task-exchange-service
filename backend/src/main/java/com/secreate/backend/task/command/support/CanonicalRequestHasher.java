package com.secreate.backend.task.command.support;

import com.secreate.backend.task.command.api.TaskCreateRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Хэш канонических полей запроса создания (SHA-256 hex): стабильный порядок
 * ключей, без пробельных различий, UUID — в нижнем регистре. Канонические поля
 * совпадают с телом TaskCreateRequest, включая draftId и correctedFromTaskId:
 * повтор ключа с любым изменённым полем даёт другой хэш и отклоняется 409.
 */
public final class CanonicalRequestHasher {

    private CanonicalRequestHasher() {
    }

    public static String canonicalJson(TaskCreateRequest request) {
        StringBuilder json = new StringBuilder(256);
        json.append('{');
        appendUuidField(json, "correctedFromTaskId", request.correctedFromTaskId());
        json.append(',');
        appendStringField(json, "description", request.description());
        json.append(',');
        appendUuidField(json, "draftId", request.draftId());
        json.append(',');
        appendStringField(json, "title", request.title());
        json.append('}');
        return json.toString();
    }

    public static String hash(TaskCreateRequest request) {
        return sha256Hex(canonicalJson(request));
    }

    private static void appendStringField(StringBuilder json, String name, String value) {
        json.append('"').append(name).append("\":").append(escape(value));
    }

    private static void appendUuidField(StringBuilder json, String name, java.util.UUID value) {
        json.append('"').append(name).append("\":");
        if (value == null) {
            json.append("null");
        } else {
            json.append('"').append(value.toString()).append('"');
        }
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
        return out.toString();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }
}
