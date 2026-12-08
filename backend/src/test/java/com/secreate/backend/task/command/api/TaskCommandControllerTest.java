package com.secreate.backend.task.command.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.task.command.domain.TaskCommandException;
import com.secreate.backend.task.command.domain.TaskCommandService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Контракт endpoint POST /api/tasks: коды ответов, единый ErrorResponse
 * без stack trace, порядок валидации (401 раньше тела, заголовок ключа
 * до тела) и передача логина инициатора из Principal сессии.
 */
class TaskCommandControllerTest {

    private static final Principal INITIATOR = () -> "initiator-a";

    private final TaskCommandService service = mock(TaskCommandService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mvc = MockMvcBuilders.standaloneSetup(new TaskCommandController(service))
                .setMessageConverters(
                        new org.springframework.http.converter.StringHttpMessageConverter(),
                        new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @Test
    void createsTaskWith201AndFullDetails() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenReturn(new TaskCommandResult(true, details(businessTaskId, null)));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Название\",\"description\":\"Описание\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.businessTaskId").value(businessTaskId.toString()))
                .andExpect(jsonPath("$.title").value("Название"))
                .andExpect(jsonPath("$.description").value("Описание"))
                .andExpect(jsonPath("$.initiatorLogin").value("initiator-a"))
                .andExpect(jsonPath("$.createdAt").isString())
                .andExpect(jsonPath("$.correctedFromTaskId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.userStatus").value("SENDING"))
                .andExpect(jsonPath("$.acceptance.confirmed").value(false))
                .andExpect(jsonPath("$.acceptance.confirmedAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.requiredAction.type").value("NONE"))
                .andExpect(jsonPath("$.requiredAction.message").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.actualResult.outcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.actualResult.payload").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.actualResult.userMessage").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.manualClose").value(org.hamcrest.Matchers.nullValue()));
    }

    @Test
    void returns200ForReplay() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID originId = UUID.randomUUID();
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenReturn(new TaskCommandResult(false, details(businessTaskId, originId)));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Название\",\"description\":\"Описание\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(businessTaskId.toString()))
                .andExpect(jsonPath("$.correctedFromTaskId").value(originId.toString()));
    }

    @Test
    void rejectsAnonymousRequestWith401() throws Exception {
        mvc.perform(post("/api/tasks")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.path").value("/api/tasks"));

        verify(service, never()).createOrReplay(any(), any(), any());
    }

    @Test
    void rejectsMissingIdempotencyKeyWith400AndFieldError() throws Exception {
        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.path").value("/api/tasks"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"))
                .andExpect(jsonPath("$.fieldErrors[0].message").isString());

        verify(service, never()).createOrReplay(any(), any(), any());
    }

    @Test
    void rejectsInvalidIdempotencyKeyLength() throws Exception {
        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "k".repeat(256))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
    }

    @Test
    void acceptsKeyAtMaxLength() throws Exception {
        String key = "k".repeat(255);
        when(service.createOrReplay(eq("initiator-a"), eq(key), any()))
                .thenReturn(new TaskCommandResult(true, details(UUID.randomUUID(), null)));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void rejectsInvalidBodyWith400BeforeService() throws Exception {
        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"\",\"description\":\"d\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\",\"draftId\":\"oops\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("draftId"));

        verify(service, never()).createOrReplay(any(), any(), any());
    }

    @Test
    void mapsIdempotencyConflictTo409() throws Exception {
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenThrow(new TaskCommandException(409, ErrorCode.IDEMPOTENCY_CONFLICT,
                        "Ключ идемпотентности уже использован с другими полями запроса"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"))
                .andExpect(jsonPath("$.message").value("Ключ идемпотентности уже использован с другими полями запроса"));
    }

    @Test
    void mapsForeignCorrectedOriginTo404WithoutDisclosure() throws Exception {
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenThrow(new TaskCommandException(404, ErrorCode.NOT_FOUND, "Исходное задание не найдено"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\","
                                + "\"correctedFromTaskId\":\"8a4d1b20-6c7e-4d9f-8b2e-3f5a7c9d1e40\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void mapsIneligibleCorrectedOriginTo409() throws Exception {
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenThrow(new TaskCommandException(409, ErrorCode.INVALID_STATE_TRANSITION,
                        "Исходное задание не находится в состоянии постоянной ошибки содержимого"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));
    }

    @Test
    void errorResponseNeverContainsStackTraceOrInternals() throws Exception {
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenThrow(new IllegalStateException("connection reset by peer"));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Внутренняя ошибка сервера"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.stackTrace").doesNotExist())
                .andExpect(jsonPath("$.exception").doesNotExist());
    }

    @Test
    void passesParsedRequestToService() throws Exception {
        UUID draftId = UUID.randomUUID();
        when(service.createOrReplay(eq("initiator-a"), eq("key-1"), any()))
                .thenReturn(new TaskCommandResult(true, details(UUID.randomUUID(), null)));

        mvc.perform(post("/api/tasks")
                        .principal(INITIATOR)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"description\":\"d\",\"draftId\":\"" + draftId + "\"}"))
                .andExpect(status().isCreated());

        verify(service).createOrReplay(eq("initiator-a"), eq("key-1"),
                org.mockito.ArgumentMatchers.argThat(request ->
                        request.title().equals("t") && request.description().equals("d")
                                && request.draftId().equals(draftId)));
    }

    private TaskDetails details(UUID businessTaskId, UUID correctedFromTaskId) {
        return new TaskDetails(
                businessTaskId,
                "Название",
                "Описание",
                OffsetDateTime.of(2026, 12, 8, 10, 15, 30, 0, ZoneOffset.UTC),
                "initiator-a",
                correctedFromTaskId,
                TaskDetails.UserStatus.SENDING,
                new TaskDetails.Acceptance(false, null),
                new TaskDetails.RequiredAction(TaskDetails.RequiredAction.RequiredActionType.NONE, null),
                new TaskDetails.ActualResult(TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED, null, null),
                null);
    }
}
