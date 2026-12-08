package com.secreate.backend.task.command.support;

import com.secreate.backend.task.command.api.TaskCreateRequest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Каноническое представление хэша запроса: стабильный порядок ключей,
 * нормализация UUID, экранирование строк; изменение любого канонического
 * поля (включая draftId) меняет хэш.
 */
class CanonicalRequestHasherTest {

    private static final UUID DRAFT_ID = UUID.fromString("7f3c2a10-5b6d-4c8e-9a1f-2e4d6b8c0a31");
    private static final UUID ORIGIN_ID = UUID.fromString("8a4d1b20-6c7e-4d9f-8b2e-3f5a7c9d1e40");

    @Test
    void canonicalJsonHasStableKeyOrderAndFormat() {
        TaskCreateRequest request = new TaskCreateRequest("Заголовок", "Описание", DRAFT_ID, ORIGIN_ID);

        assertThat(CanonicalRequestHasher.canonicalJson(request))
                .isEqualTo("{\"correctedFromTaskId\":\"8a4d1b20-6c7e-4d9f-8b2e-3f5a7c9d1e40\","
                        + "\"description\":\"Описание\","
                        + "\"draftId\":\"7f3c2a10-5b6d-4c8e-9a1f-2e4d6b8c0a31\","
                        + "\"title\":\"Заголовок\"}");
    }

    @Test
    void canonicalJsonWritesNullForAbsentOptionals() {
        TaskCreateRequest request = new TaskCreateRequest("t", "d", null, null);

        assertThat(CanonicalRequestHasher.canonicalJson(request))
                .isEqualTo("{\"correctedFromTaskId\":null,\"description\":\"d\",\"draftId\":null,\"title\":\"t\"}");
    }

    @Test
    void hashIsSha256HexOfCanonicalJson() throws Exception {
        TaskCreateRequest request = new TaskCreateRequest("Заголовок", "Описание", DRAFT_ID, ORIGIN_ID);
        byte[] expected = MessageDigest.getInstance("SHA-256")
                .digest(CanonicalRequestHasher.canonicalJson(request).getBytes(StandardCharsets.UTF_8));

        StringBuilder hex = new StringBuilder(64);
        for (byte b : expected) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }

        assertThat(CanonicalRequestHasher.hash(request)).isEqualTo(hex.toString());
        assertThat(CanonicalRequestHasher.hash(request)).matches("^[0-9a-f]{64}$");
    }

    @Test
    void everyCanonicalFieldChangeAltersHash() {
        TaskCreateRequest baseline = new TaskCreateRequest("same", "same", DRAFT_ID, null);
        String baselineHash = CanonicalRequestHasher.hash(baseline);

        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("same ", "same", DRAFT_ID, null)))
                .isNotEqualTo(baselineHash);
        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("same", "same ", DRAFT_ID, null)))
                .isNotEqualTo(baselineHash);
        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("same", "same", null, null)))
                .isNotEqualTo(baselineHash);
        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("same", "same", DRAFT_ID, ORIGIN_ID)))
                .isNotEqualTo(baselineHash);
    }

    @Test
    void uuidCaseDoesNotChangeHash() {
        UUID uppercase = UUID.fromString("7F3C2A10-5B6D-4C8E-9A1F-2E4D6B8C0A31");

        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("t", "d", uppercase, null)))
                .isEqualTo(CanonicalRequestHasher.hash(new TaskCreateRequest("t", "d", DRAFT_ID, null)));
    }

    @Test
    void escapingIsDeterministic() {
        TaskCreateRequest withQuotes = new TaskCreateRequest("a\"b\\c\nd", "x", null, null);

        assertThat(CanonicalRequestHasher.canonicalJson(withQuotes))
                .isEqualTo("{\"correctedFromTaskId\":null,\"description\":\"x\","
                        + "\"draftId\":null,\"title\":\"a\\\"b\\\\c\\nd\"}");
        assertThat(CanonicalRequestHasher.hash(new TaskCreateRequest("a\"b", "d", null, null)))
                .isNotEqualTo(CanonicalRequestHasher.hash(new TaskCreateRequest("a'b", "d", null, null)));
    }
}
