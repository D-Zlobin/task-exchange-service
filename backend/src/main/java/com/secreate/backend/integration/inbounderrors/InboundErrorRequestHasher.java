package com.secreate.backend.integration.inbounderrors;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Канонические формы и хэши тел действий над входящими ошибками для
 * action_keys.request_hash (main-db §3.7). Reprocess не имеет тела — хэш
 * константен, поэтому повтор ключа всегда воспроизведение. Для resolve
 * хэшируется каноническая причина (та же нормализация, что у ручных действий
 * оператора: обрезка, схлопывание пробельных серий, нижний регистр), поэтому
 * повтор ключа с причиной, отличающейся только пробелами/регистром, остаётся
 * тем же запросом, а другая причина даёт 409 IDEMPOTENCY_CONFLICT.
 */
final class InboundErrorRequestHasher {

    private InboundErrorRequestHasher() {
    }

    /** Каноническая форма причины: обрезка, схлопывание пробельных серий, нижний регистр. */
    static String normalizeReason(String reason) {
        return reason.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    static String reprocessRequestHash() {
        return sha256Hex("{\"action\":\"INBOUND_ERROR_REPROCESS\"}");
    }

    static String resolveRequestHash(String reasonNorm) {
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
