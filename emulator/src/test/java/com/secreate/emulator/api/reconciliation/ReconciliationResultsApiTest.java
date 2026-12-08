package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-03-09E против реальной PostgreSQL: курсорная выдача
 * GET /external-api/results по монотонному sequence, границы и порядок,
 * страницы hasMore/nextCursor, видимость всех состояний доставки, каноническая
 * схема ResultMessage и строгая read-only семантика.
 */
class ReconciliationResultsApiTest extends ReconciliationApiTestBase {

    @Test
    void emptyPageKeepsCursorAtAfter() {
        long base = maxResultSeq();

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(body.get("items")).isEmpty();
        assertThat(body.get("nextCursor").asLong()).isEqualTo(base);
        assertThat(body.get("hasMore").asBoolean()).isFalse();
        Set<String> names = new TreeSet<>();
        body.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("hasMore", "items", "nextCursor");

        JsonNode beyond = getResultsOk("?after=" + (base + 1000));
        assertThat(beyond.get("items")).isEmpty();
        assertThat(beyond.get("nextCursor").asLong()).isEqualTo(base + 1000);
        assertThat(beyond.get("hasMore").asBoolean()).isFalse();
    }

    @Test
    void omittedParametersMeanAfterZeroAndLimitHundred() {
        JsonNode implicit = getResultsOk("");
        JsonNode explicit = getResultsOk("?after=0&limit=100");

        assertThat(implicit).isEqualTo(explicit);
        assertThat(sequencesOf(implicit)).isSorted();
    }

    @Test
    void afterCursorIsExclusiveAndOrderFollowsSequenceNotOccurredAt() {
        long base = maxResultSeq();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, now, null);
        // occurredAt намеренно убывает по мере роста sequence: порядок сверки —
        // только возрастание sequence, occurred_at на выдачу не влияет.
        long seq1 = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", now.plusSeconds(30), now, null);
        long seq2 = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", now.plusSeconds(20), now.plusSeconds(1), null);
        long seq3 = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", now.plusSeconds(10), now.plusSeconds(2), null);

        JsonNode all = getResultsOk("?after=" + base);
        assertThat(sequencesOf(all)).containsExactly(seq1, seq2, seq3);
        assertThat(all.get("nextCursor").asLong()).isEqualTo(seq3);
        assertThat(all.get("hasMore").asBoolean()).isFalse();

        JsonNode tail = getResultsOk("?after=" + seq1);
        assertThat(sequencesOf(tail)).containsExactly(seq2, seq3);
        assertThat(tail.get("nextCursor").asLong()).isEqualTo(seq3);
    }

    @Test
    void limitPaginatesWithHasMoreAndNextCursorAcrossPages() {
        long base = maxResultSeq();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, now, null);
        long[] seqs = new long[5];
        for (int i = 0; i < seqs.length; i++) {
            seqs[i] = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                    "AUTOMATIC", "PENDING", now.plusSeconds(i), now, null);
        }

        JsonNode page1 = getResultsOk("?after=" + base + "&limit=2");
        assertThat(sequencesOf(page1)).containsExactly(seqs[0], seqs[1]);
        assertThat(page1.get("hasMore").asBoolean()).isTrue();
        assertThat(page1.get("nextCursor").asLong()).isEqualTo(seqs[1]);

        JsonNode page2 = getResultsOk("?after=" + page1.get("nextCursor").asLong() + "&limit=2");
        assertThat(sequencesOf(page2)).containsExactly(seqs[2], seqs[3]);
        assertThat(page2.get("hasMore").asBoolean()).isTrue();
        assertThat(page2.get("nextCursor").asLong()).isEqualTo(seqs[3]);

        JsonNode page3 = getResultsOk("?after=" + page2.get("nextCursor").asLong() + "&limit=2");
        assertThat(sequencesOf(page3)).containsExactly(seqs[4]);
        assertThat(page3.get("hasMore").asBoolean()).isFalse();
        assertThat(page3.get("nextCursor").asLong()).isEqualTo(seqs[4]);

        JsonNode page4 = getResultsOk("?after=" + page3.get("nextCursor").asLong() + "&limit=2");
        assertThat(page4.get("items")).isEmpty();
        assertThat(page4.get("hasMore").asBoolean()).isFalse();
        assertThat(page4.get("nextCursor").asLong()).isEqualTo(seqs[4]);
    }

    @Test
    void limitEqualToRemainingCountFinishesPagination() {
        long base = maxResultSeq();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, now, null);
        long[] seqs = new long[3];
        for (int i = 0; i < seqs.length; i++) {
            seqs[i] = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                    "AUTOMATIC", "PENDING", now.plusSeconds(i), now, null);
        }

        JsonNode body = getResultsOk("?after=" + base + "&limit=3");

        assertThat(sequencesOf(body)).containsExactly(seqs[0], seqs[1], seqs[2]);
        assertThat(body.get("hasMore").asBoolean()).isFalse();
        assertThat(body.get("nextCursor").asLong()).isEqualTo(seqs[2]);
    }

    @Test
    void resultsAreVisibleRegardlessOfDeliveryModeAndStatus() {
        long base = maxResultSeq();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, now, null);
        long pending = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", now, now, null);
        long delayed = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "SCHEDULED_DELAY", now.plusSeconds(1), now, null);
        long held = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "HELD", now.plusSeconds(2), now, null);
        long delivered = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "DELIVERED", now.plusSeconds(3), now, null);
        long manual = insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "MANUAL", "PENDING", now.plusSeconds(4), now, null);

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(sequencesOf(body)).containsExactly(pending, delayed, held, delivered, manual);
        assertThat(body.get("hasMore").asBoolean()).isFalse();
        assertThat(body.get("nextCursor").asLong()).isEqualTo(manual);
    }

    @Test
    void successItemMatchesCanonicalResultMessageSchema() {
        long base = maxResultSeq();
        OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        long task = insertTask(businessTaskId);
        long operation = insertOperation(operationId, task, occurredAt, correlationId);
        long seq = insertResult(resultId, task, operation, "EXECUTION", "SUCCESS",
                "{\"processed\":true,\"answer\":42}", "AUTOMATIC", "PENDING", occurredAt, occurredAt, correlationId);

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(body.get("items")).hasSize(1);
        JsonNode item = body.get("items").get(0);
        Set<String> names = new TreeSet<>();
        item.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("businessTaskId", "correlationId", "occurredAt", "operationId",
                "outcome", "payload", "resultId", "sequence", "source");
        assertThat(item.get("resultId").asText()).isEqualTo(resultId.toString());
        assertThat(item.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(item.get("source").asText()).isEqualTo("EXECUTION");
        assertThat(item.get("operationId").asText()).isEqualTo(operationId.toString());
        assertThat(item.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(item.get("payload").get("processed").asBoolean()).isTrue();
        assertThat(item.get("payload").get("answer").asInt()).isEqualTo(42);
        assertThat(item.get("sequence").asLong()).isEqualTo(seq);
        assertThat(item.get("correlationId").asText()).isEqualTo(correlationId.toString());
        assertThat(OffsetDateTime.parse(item.get("occurredAt").asText()).toInstant())
                .isEqualTo(occurredAt.toInstant());
    }

    @Test
    void failureItemCarriesErrorMessageWithoutPayloadAndCorrelationId() {
        long base = maxResultSeq();
        OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        UUID resultId = UUID.randomUUID();
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, occurredAt, null);
        long seq = insertResult(resultId, task, operation, "EXECUTION", "FAILURE",
                "AUTOMATIC", "PENDING", occurredAt, occurredAt, null);

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(body.get("items")).hasSize(1);
        JsonNode item = body.get("items").get(0);
        Set<String> names = new TreeSet<>();
        item.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("businessTaskId", "errorMessage", "occurredAt", "operationId",
                "outcome", "resultId", "sequence", "source");
        assertThat(item.get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(item.get("errorMessage").asText()).isEqualTo("Имитация ошибки бизнес-исполнения");
        assertThat(item.get("sequence").asLong()).isEqualTo(seq);
    }

    @Test
    void correctedResultIsExposedWithNullOperationId() {
        long base = maxResultSeq();
        OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long seq = insertResult(UUID.randomUUID(), task, null, "CORRECTED", "SUCCESS",
                "MANUAL", "PENDING", occurredAt, occurredAt, null);

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(body.get("items")).hasSize(1);
        JsonNode item = body.get("items").get(0);
        assertThat(item.get("source").asText()).isEqualTo("CORRECTED");
        assertThat(item.get("operationId").isNull()).isTrue();
        assertThat(item.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(item.get("sequence").asLong()).isEqualTo(seq);
    }

    @Test
    void resultOfAcceptedTaskIsAvailableForReconciliation() throws Exception {
        long base = maxResultSeq();
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        Map<String, String> request = new LinkedHashMap<>();
        request.put("businessTaskId", businessTaskId.toString());
        request.put("operationId", operationId.toString());
        request.put("title", "Сверка результата");
        request.put("description", "Задание для проверки доступности результата сверке");

        ResponseEntity<String> submitted = restTemplate.postForEntity("/external-api/tasks",
                new HttpEntity<>(objectMapper.writeValueAsString(request), headers), String.class);
        assertThat(submitted.getStatusCode().value()).isEqualTo(202);

        JsonNode body = getResultsOk("?after=" + base);

        assertThat(body.get("items")).hasSize(1);
        JsonNode item = body.get("items").get(0);
        assertThat(item.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(item.get("operationId").asText()).isEqualTo(operationId.toString());
        assertThat(item.get("source").asText()).isEqualTo("EXECUTION");
        assertThat(item.get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(item.get("payload").get("processed").asBoolean()).isTrue();
        assertThat(item.get("sequence").asLong()).isGreaterThan(base);
        assertThat(body.get("nextCursor").asLong()).isEqualTo(item.get("sequence").asLong());
        assertThat(body.get("hasMore").asBoolean()).isFalse();
    }

    @Test
    void readingDoesNotMutateJournalsOrDeliveryState() {
        long base = maxResultSeq();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        long task = insertTask(UUID.randomUUID());
        long operation = insertOperation(UUID.randomUUID(), task, now, null);
        insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "SUCCESS",
                "AUTOMATIC", "PENDING", now, now, null);
        insertResult(UUID.randomUUID(), task, operation, "EXECUTION", "FAILURE",
                "AUTOMATIC", "HELD", now.plusSeconds(1), now, null);

        long resultsBefore = tableCount("result");
        long commandsBefore = tableCount("delivery_command");
        long attemptsBefore = tableCount("delivery_attempt");
        long auditBefore = tableCount("external_audit");
        Map<Long, String> statusesBefore = deliveryStatuses();

        getResultsOk("?after=" + base);
        getResultsOk("?after=" + base + "&limit=1");
        getResultsOk("?after=0&limit=1000");

        assertThat(tableCount("result")).isEqualTo(resultsBefore);
        assertThat(tableCount("delivery_command")).isEqualTo(commandsBefore);
        assertThat(tableCount("delivery_attempt")).isEqualTo(attemptsBefore);
        assertThat(tableCount("external_audit")).isEqualTo(auditBefore);
        assertThat(deliveryStatuses()).isEqualTo(statusesBefore);
    }
}
