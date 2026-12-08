package com.secreate.backend.operator.actions;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Канонические формы и хэши тел ручных действий для action_keys.request_hash
 * (main-db §3.7). Retry не имеет тела — хэш константен, поэтому повтор ключа
 * на то же задание всегда воспроизведение. Для manual-close хэшируется
 * каноническая причина (reason_norm, main-db §3.5): повтор ключа с причиной,
 * отличающейся только пробелами/регистром, остаётся тем же запросом, а другая
 * причина даёт 409 IDEMPOTENCY_CONFLICT.
 */
final class ActionRequestHasher {

    private ActionRequestHasher() {
    }

    /** Каноническая форма причины: обрезка, схлопывание пробельных серий, нижний регистр. */
    static String normalizeReason(String reason) {
        return reason.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static String retryRequestHash() {
        return sha256Hex("{\"action\":\"RETRY\"}");
    }

    static String closeRequestHash(String reasonNorm) {
        return sha256Hex("{\"reason\":" + escape(reasonNorm) + "}");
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
