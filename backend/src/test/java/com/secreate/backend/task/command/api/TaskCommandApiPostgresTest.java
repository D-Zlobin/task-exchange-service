package com.secreate.backend.task.command.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.secreate.backend.task.command.TaskCommandPostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.security.Principal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сквозной HTTP-цикл POST /api/tasks против реального сервиса и PostgreSQL:
 * ошибка валидации до создания не расходует ключ; повтор с тем же ключом и
 * полями возвращает 200 с тем же businessTaskId; изменённые поля — 409;
 * исправленная копия допустима только после постоянной ошибки содержимого.
 */
class TaskCommandApiPostgresTest extends TaskCommandPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private String login;
    private UUID initiatorId;
    private Principal initiator;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mvc = MockMvcBuilders.standaloneSetup(
                        new TaskCommandController(service(dataSource)))
                .setMessageConverters(
                        new org.springframework.http.converter.StringHttpMessageConverter(),
                        new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                .build();
        login = "api-" + UUID.randomUUID();
        initiatorId = insertUser(jdbc, login);
        initiator = () -> login;
    }

    @Test
    void validationErrorBeforeCreationDoesNotConsumeKey() throws Exception {
        String key = "key-validation-" + UUID.randomUUID();
        String invalidBody = "{\"title\":\"" + "t".repeat(300) + "\",\"description\":\"d\"}";

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("title"));

        assertThat(countCreationKeys(jdbc, initiatorId)).isZero();

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Исправлено\",\"description\":\"d\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Исправлено"))
                .andExpect(jsonPath("$.userStatus").value("SENDING"));

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Исправлено\",\"description\":\"d\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Исправлено"));

        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
        assertThat(countTasksByInitiator(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void replayReturnsSavedResultAndConflictOnChangedFields() throws Exception {
        String key = "key-http-" + UUID.randomUUID();
        String body = "{\"title\":\"Задание\",\"description\":\"Описание\"}";

        String created = mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String businessTaskId = new ObjectMapper().readTree(created).get("businessTaskId").asText();

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(businessTaskId));

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Другое\",\"description\":\"Описание\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        assertThat(countTasksByInitiator(jdbc, initiatorId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
    }

    @Test
    void twoIntentionalIdenticalTasksGetDistinctIds() throws Exception {
        String body = "{\"title\":\"Одинаковое\",\"description\":\"Поля\"}";

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", "key-first-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", "key-second-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        assertThat(countTasksByInitiator(jdbc, initiatorId)).isEqualTo(2);
    }

    @Test
    void correctedCopyAllowedOnlyAfterPermanentContentError() throws Exception {
        String originBody = "{\"title\":\"Исходник\",\"description\":\"с ошибкой\"}";
        String created = mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", "key-origin-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(originBody))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID originId = UUID.fromString(new ObjectMapper().readTree(created).get("businessTaskId").asText());

        String copyBody = "{\"title\":\"Исправленная копия\",\"description\":\"исправлено\","
                + "\"correctedFromTaskId\":\"" + originId + "\"}";

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", "key-copy-early-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(copyBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        jdbc.update("UPDATE delivery_queue SET exchange_state = 'ACTION_REQUIRED', "
                        + "last_error_class = 'PERMANENT_CONTENT' WHERE business_task_id = ?",
                originId);

        mvc.perform(post("/api/tasks")
                        .principal(initiator)
                        .header("Idempotency-Key", "key-copy-late-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(copyBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.correctedFromTaskId").value(originId.toString()))
                .andExpect(jsonPath("$.userStatus").value("SENDING"));
    }
}
