package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Границы параметров сверки по контракту: after >= 0 (int64), limit 1..1000.
 * Нарушения отклоняются управляемым 400 VALIDATION_ERROR с fieldErrors по схеме
 * ErrorResponse; пустые значения параметров эквивалентны значениям по умолчанию.
 */
class ReconciliationResultsValidationTest extends ReconciliationApiTestBase {

    @Test
    void negativeAfterIsRejected() {
        assertValidationError("?after=-1", "after");
    }

    @Test
    void nonNumericAfterIsRejected() {
        assertValidationError("?after=abc", "after");
    }

    @Test
    void overflowingAfterIsRejected() {
        assertValidationError("?after=9223372036854775808", "after");
    }

    @Test
    void zeroLimitIsRejected() {
        assertValidationError("?after=0&limit=0", "limit");
    }

    @Test
    void limitAboveMaximumIsRejected() {
        assertValidationError("?limit=1001", "limit");
    }

    @Test
    void nonNumericLimitIsRejected() {
        assertValidationError("?limit=ten", "limit");
    }

    @Test
    void boundaryValuesAreAccepted() {
        assertThat(getResults("?after=0&limit=1", SERVICE_TOKEN).getStatusCode().value()).isEqualTo(200);
        assertThat(getResults("?after=0&limit=1000", SERVICE_TOKEN).getStatusCode().value()).isEqualTo(200);
        assertThat(getResults("?after=9223372036854775807", SERVICE_TOKEN).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void blankParametersFallBackToDefaults() {
        ResponseEntity<String> blank = getResults("?after=&limit=", SERVICE_TOKEN);

        assertThat(blank.getStatusCode().value()).isEqualTo(200);
        assertThat(readJson(blank)).isEqualTo(getResultsOk("?after=0&limit=100"));
    }

    private void assertValidationError(String query, String field) {
        ResponseEntity<String> response = getResults(query, SERVICE_TOKEN);

        assertThat(response.getStatusCode().value()).as("GET %s%s", RESULTS_PATH, query).isEqualTo(400);
        JsonNode error = readJson(response);
        assertThat(error.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.get("status").asInt()).isEqualTo(400);
        assertThat(error.get("path").asText()).isEqualTo(RESULTS_PATH);
        JsonNode fieldErrors = error.get("fieldErrors");
        assertThat(fieldErrors).isNotNull();
        assertThat(fieldErrors).hasSize(1);
        assertThat(fieldErrors.get(0).get("field").asText()).isEqualTo(field);
        assertThat(fieldErrors.get(0).get("message").asText()).isNotBlank();
        assertNoStackTrace(response.getBody());
    }
}
