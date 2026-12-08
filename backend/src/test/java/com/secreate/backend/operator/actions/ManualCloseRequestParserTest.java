package com.secreate.backend.operator.actions;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Разбор тела manual-close: обязательная строковая причина, обрезка пробелов,
 * границы 1..1000, отказ на повреждённый JSON без расходования ключа.
 */
class ManualCloseRequestParserTest {

    private final ManualCloseRequestParser parser = new ManualCloseRequestParser();

    @Test
    void validReasonIsParsedAndTrimmed() {
        var request = parser.parse("{\"reason\":\"  Считать выполненным  \"}");
        assertThat(request.reason()).isEqualTo("Считать выполненным");
    }

    @Test
    void unknownFieldsAreIgnored() {
        var request = parser.parse("{\"reason\":\"Причина\",\"comment\":123}");
        assertThat(request.reason()).isEqualTo("Причина");
    }

    @Test
    void boundaryLengthsAreAccepted() {
        String max = "я".repeat(1000);
        assertThat(parser.parse("{\"reason\":\"" + max + "\"}").reason()).hasSize(1000);
        assertThat(parser.parse("{\"reason\":\" а \"}").reason()).isEqualTo("а");
    }

    @Test
    void missingBlankTooLongAndNonTextualReasonsAreRejected() {
        assertValidationError(null, null);
        assertValidationError("{}", "reason");
        assertValidationError("{\"reason\":null}", "reason");
        assertValidationError("{\"reason\":\"   \"}", "reason");
        assertValidationError("{\"reason\":\"" + "я".repeat(1001) + "\"}", "reason");
        assertValidationError("{\"reason\":42}", "reason");
    }

    @Test
    void brokenJsonAndNonObjectBodiesAreRejected() {
        assertValidationError("not-json", null);
        assertValidationError("[1,2]", null);
        assertValidationError("", null);
        assertValidationError("{\"reason\":\"ок\"} trailing", null);
    }

    private void assertValidationError(String body, String expectedField) {
        assertThatThrownBy(() -> parser.parse(body))
                .isInstanceOfSatisfying(OperatorTaskActionException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.code()).isEqualTo("VALIDATION_ERROR");
                    if (expectedField != null) {
                        assertThat(e.fieldErrors()).anySatisfy(
                                error -> assertThat(error.field()).isEqualTo(expectedField));
                    }
                });
    }
}
