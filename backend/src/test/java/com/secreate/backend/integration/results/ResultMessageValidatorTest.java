package com.secreate.backend.integration.results;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Табличные проверки строгой валидации схемы IntegrationResultMessage основного
 * OpenAPI: обязательность, форматы, условные payload/errorMessage, запрет
 * лишних полей, operationId = null для CORRECTED, извлечение идентификаторов
 * из повреждённых сообщений (включая случай без business_task_id).
 */
class ResultMessageValidatorTest {

    private final ResultMessageValidator validator = new ResultMessageValidator();

    private static String base() {
        return "{\"resultId\":\"" + UUID.randomUUID() + "\",\"businessTaskId\":\"" + UUID.randomUUID() + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + UUID.randomUUID() + "\","
                + "\"outcome\":\"SUCCESS\",\"payload\":{\"ok\":true},"
                + "\"occurredAt\":\"2026-12-08T10:15:30Z\",\"sequence\":9,"
                + "\"correlationId\":\"" + UUID.randomUUID() + "\"}";
    }

    @Test
    void canonicalSuccessAndFailureAndCorrectedMessagesAreAccepted() {
        assertThat(validator.validate(base()).valid()).isTrue();

        String failure = base()
                .replace("\"outcome\":\"SUCCESS\"", "\"outcome\":\"FAILURE\"")
                .replace("\"payload\":{\"ok\":true},", "\"errorMessage\":\"Ошибка исполнения\",");
        ResultMessageValidator.ValidationOutcome failureOutcome = validator.validate(failure);
        assertThat(failureOutcome.valid()).isTrue();
        assertThat(failureOutcome.message().payloadJson()).isNull();
        assertThat(failureOutcome.message().errorMessage()).isEqualTo("Ошибка исполнения");

        String corrected = base()
                .replace("\"EXECUTION\"", "\"CORRECTED\"")
                .replaceAll("\"operationId\":\"[^\"]+\"", "\"operationId\":null");
        assertThat(validator.validate(corrected).valid()).isTrue();
    }

    @Test
    void nonJsonAndNonObjectBodiesAreRejected() {
        assertThat(validator.validate("{broken").valid()).isFalse();
        assertThat(validator.validate("[1,2]").valid()).isFalse();
        assertThat(validator.validate("\"text\"").valid()).isFalse();
        assertThat(validator.validate("").valid()).isFalse();
        assertThat(validator.validate(null).valid()).isFalse();
    }

    @Test
    void eachRequiredFieldMustBePresent() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        for (String field : new String[]{
                "resultId", "businessTaskId", "source", "outcome", "occurredAt", "sequence"}) {
            com.fasterxml.jackson.databind.node.ObjectNode body =
                    (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(base());
            body.remove(field);
            assertThat(validator.validate(body.toString()).valid())
                    .as("поле %s обязательно", field)
                    .isFalse();
        }
    }

    @Test
    void formatsAreEnforced() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode body =
                (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(base());
        body.put("resultId", "not-a-uuid");
        assertThat(validator.validate(body.toString()).valid()).isFalse();

        assertThat(validator.validate(base().replace("\"EXECUTION\"", "\"WEIRD\"")).valid()).isFalse();
        assertThat(validator.validate(base().replace("\"SUCCESS\"", "\"MAYBE\"")).valid()).isFalse();
        assertThat(validator.validate(base().replace(
                "\"occurredAt\":\"2026-12-08T10:15:30Z\"", "\"occurredAt\":\"вчера\"")).valid()).isFalse();
        assertThat(validator.validate(base().replace("\"sequence\":9", "\"sequence\":-1")).valid()).isFalse();
        assertThat(validator.validate(base().replace("\"sequence\":9", "\"sequence\":1.5")).valid()).isFalse();
        assertThat(validator.validate(base().replace("\"sequence\":9",
                "\"sequence\":\"9\"")).valid()).isFalse();
    }

    @Test
    void outcomeSpecificFieldsAreEnforced() {
        assertThat(validator.validate(base().replace("\"payload\":{\"ok\":true},", "")).valid()).isFalse();
        assertThat(validator.validate(base().replace("\"payload\":{\"ok\":true},",
                "\"payload\":{\"ok\":true},\"errorMessage\":\"лишнее\",")).valid()).isFalse();

        String failure = base()
                .replace("\"outcome\":\"SUCCESS\"", "\"outcome\":\"FAILURE\"")
                .replace("\"payload\":{\"ok\":true},", "\"errorMessage\":\"Ошибка\",");
        assertThat(validator.validate(failure.replace("\"errorMessage\":\"Ошибка\",", "")).valid()).isFalse();
        assertThat(validator.validate(failure.replace("\"errorMessage\":\"Ошибка\"",
                "\"errorMessage\":\"Ошибка\",\"payload\":{\"ok\":true}")).valid()).isFalse();
        assertThat(validator.validate(failure.replace("Ошибка", "")).valid()).isFalse();
        assertThat(validator.validate(failure.replace("Ошибка", "x".repeat(4001))).valid()).isFalse();
    }

    @Test
    void unknownFieldsAndCorrectedOperationAreRejected() {
        assertThat(validator.validate(base().replace(
                "\"sequence\":9", "\"sequence\":9,\"extra\":1")).valid()).isFalse();

        String correctedWithOperation = base().replace("\"EXECUTION\"", "\"CORRECTED\"");
        assertThat(validator.validate(correctedWithOperation).valid()).isFalse();
    }

    @Test
    void identifiersAreExtractedWhenParseable() {
        UUID businessTaskId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        String body = "{\"resultId\":\"" + resultId + "\",\"businessTaskId\":\"" + businessTaskId + "\","
                + "\"source\":\"EXECUTION\",\"operationId\":\"" + operationId + "\","
                + "\"outcome\":\"MAYBE\"}";

        ResultMessageValidator.ExtractedIds ids = validator.extractIdentifiers(body);
        assertThat(ids.businessTaskId()).isEqualTo(businessTaskId);
        assertThat(ids.resultId()).isEqualTo(resultId);
        assertThat(ids.operationId()).isEqualTo(operationId);

        ResultMessageValidator.ExtractedIds missing = validator.extractIdentifiers("{\"outcome\":\"SUCCESS\"}");
        assertThat(missing.businessTaskId()).isNull();
        assertThat(missing.resultId()).isNull();
        assertThat(missing.operationId()).isNull();

        ResultMessageValidator.ExtractedIds unparsed = validator.extractIdentifiers("{broken");
        assertThat(unparsed.businessTaskId()).isNull();
    }
}
