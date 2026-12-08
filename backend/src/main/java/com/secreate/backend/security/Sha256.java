package com.secreate.backend.security;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 в шестнадцатеричном виде: в cookie уходит производный токен сессии,
 * в БД (user_sessions.token_hash) хранится только его хэш (main-db §3.2).
 */
@Component
final class Sha256 {

    private Sha256() {
    }

    static String hex(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 недоступен", e);
        }
    }
}
