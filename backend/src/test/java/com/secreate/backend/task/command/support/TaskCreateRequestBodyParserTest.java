package com.secreate.backend.task.command.support;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.domain.TaskCommandException;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Правила серверной валидации TaskCreateRequest до транзакции:
 * обязательность и длины полей, строгие типы, каноническая форма UUID.
 */
class TaskCreateRequestBodyParserTest {

    private final TaskCreateRequestBodyParser parser = new TaskCreateRequestBodyParser();

    @Test
    void parsesMinimalBody() {
        TaskCreateRequest request = parser.parse("{\"title\":\"Отчёт\",\"description\":\"Сформировать данные\"}");

        assertThat(request.title()).isEqualTo("Отчёт");
        assertThat(request.description()).isEqualTo("Сформировать данные");
        assertThat(request.draftId()).isNull();
        assertThat(request.correctedFromTaskId()).isNull();
    }

    @Test
    void parsesFullBodyAndNormalizesUppercaseUuid() {
        UUID draftId = UUID.randomUUID();
        UUID originId = UUID.randomUUID();
        String body = "{\"title\":\"t\",\"description\":\"d\",\"draftId\":\"" + draftId + "\","
                + "\"correctedFromTaskId\":\"" + originId + "\"}";

        TaskCreateRequest request = parser.parse(body);

        assertThat(request.draftId()).isEqualTo(draftId);
        assertThat(request.correctedFromTaskId()).isEqualTo(originId);
    }

    @Test
    void acceptsExplicitNullForOptionalFields() {
        TaskCreateRequest request = parser.parse(
                "{\"title\":\"t\",\"description\":\"d\",\"draftId\":null,\"correctedFromTaskId\":null}");

        assertThat(request.draftId()).isNull();
        assertThat(request.correctedFromTaskId()).isNull();
    }

    @Test
    void rejectsMissingBody() {
        assertThatThrownBy(() -> parser.parse(null))
                .isInstanceOf(TaskCommandException.class)
                .extracting(e -> ((TaskCommandException) e).status(),
                        e -> ((TaskCommandException) e).code())
                .containsExactly(400, ErrorCode.VALIDATION_ERROR);
    }

    @Test
    void rejectsMalformedJsonAndNonObjectRoots() {
        assertValidationError("{");
        assertValidationError("{} {}");
        assertValidationError("[1,2]");
        assertValidationError("\"string\"");
        assertValidationError("null");
    }

    @Test
    void rejectsMissingAndEmptyTitle() {
        TaskCommandException missing = catchValidationError("{\"description\":\"d\"}");
        assertThat(missing.fieldErrors()).anyMatch(f -> f.field().equals("title"));

        TaskCommandException empty = catchValidationError("{\"title\":\"\",\"description\":\"d\"}");
        assertThat(empty.fieldErrors()).anyMatch(f -> f.field().equals("title"));
    }

    @Test
    void acceptsBoundaryLengths() {
        String title255 = "t".repeat(255);
        String description4000 = "d".repeat(4000);

        TaskCreateRequest request = parser.parse(
                "{\"title\":\"" + title255 + "\",\"description\":\"" + description4000 + "\"}");

        assertThat(request.title()).hasSize(255);
        assertThat(request.description()).hasSize(4000);
    }

    @Test
    void rejectsExceededLengths() {
        TaskCommandException titleTooLong = catchValidationError(
                "{\"title\":\"" + "t".repeat(256) + "\",\"description\":\"d\"}");
        assertThat(titleTooLong.fieldErrors()).anyMatch(f -> f.field().equals("title"));

        TaskCommandException descriptionTooLong = catchValidationError(
                "{\"title\":\"t\",\"description\":\"" + "d".repeat(4001) + "\"}");
        assertThat(descriptionTooLong.fieldErrors()).anyMatch(f -> f.field().equals("description"));
    }

    @Test
    void rejectsNonStringScalarsWithoutCoercion() {
        assertThat(catchValidationError("{\"title\":123,\"description\":\"d\"}").fieldErrors())
                .anyMatch(f -> f.field().equals("title"));
        assertThat(catchValidationError("{\"title\":true,\"description\":\"d\"}").fieldErrors())
                .anyMatch(f -> f.field().equals("title"));
        assertThat(catchValidationError("{\"title\":\"t\",\"description\":[\"d\"]}").fieldErrors())
                .anyMatch(f -> f.field().equals("description"));
    }

    @Test
    void collectsAllFieldErrorsAtOnce() {
        TaskCommandException error = catchValidationError("{\"title\":\"\",\"draftId\":\"not-a-uuid\"}");

        assertThat(error.fieldErrors()).extracting(f -> f.field())
                .containsExactlyInAnyOrder("title", "description", "draftId");
    }

    @Test
    void rejectsInvalidOptionalUuids() {
        assertThat(catchValidationError(
                "{\"title\":\"t\",\"description\":\"d\",\"draftId\":\"not-a-uuid\"}").fieldErrors())
                .anyMatch(f -> f.field().equals("draftId"));
        assertThat(catchValidationError(
                "{\"title\":\"t\",\"description\":\"d\",\"correctedFromTaskId\":123}").fieldErrors())
                .anyMatch(f -> f.field().equals("correctedFromTaskId"));
        assertThat(catchValidationError(
                "{\"title\":\"t\",\"description\":\"d\",\"draftId\":\"1-1-1-1-1\"}").fieldErrors())
                .anyMatch(f -> f.field().equals("draftId"));
    }

    private void assertValidationError(String body) {
        assertThatThrownBy(() -> parser.parse(body))
                .isInstanceOf(TaskCommandException.class)
                .extracting(e -> ((TaskCommandException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_ERROR);
    }

    private TaskCommandException catchValidationError(String body) {
        return org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> parser.parse(body), TaskCommandException.class);
    }
}
