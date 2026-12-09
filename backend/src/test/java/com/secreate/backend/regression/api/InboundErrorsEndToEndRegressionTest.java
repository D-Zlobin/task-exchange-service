package com.secreate.backend.regression.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S06-WP06-02-12…14 — реестр входящих ошибок через полный серверный стек:
 * неаутентифицированный callback фиксируется фильтром сервисной
 * аутентификации до отказа цепочки и не может быть обработан повторно;
 * повреждённые и неизвестные сообщения регистрируются с безопасным payload и
 * без изменения бизнес-состояния; reprocess использует сохранённое сообщение,
 * автоматически закрывает ошибку и идемпотентен по ключу (П09.1–6, доменные
 * правила входящих ошибок).
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-delay=PT10M",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
class InboundErrorsEndToEndRegressionTest extends RegressionApiTestBase {

    private static final String WRONG_TOKEN = "s06-wp06-02-wrong-token";

    @Test
    void s06Wp060212_unauthenticatedCallbackIsRecordedAndOnlyResolvableManually() throws Exception {
        String operator = login("operator", "operator-password");
        UUID resultId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        String message = successResultMessage(resultId, taskId, UUID.randomUUID(), 1, utcNow().minusMinutes(5));

        // Сообщение с неверным сервисным токеном отклонено; фильтр записал его в реестр.
        callbackWithToken(WRONG_TOKEN, message)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        UUID publicId = jdbcTemplate.queryForObject(
                "SELECT public_id FROM inbound_errors WHERE error_class = 'UNAUTHENTICATED'",
                UUID.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT auth_passed FROM inbound_errors WHERE public_id = ?", Boolean.class, publicId))
                .isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM inbound_errors WHERE public_id = ?", String.class, publicId))
                .isEqualTo("OPEN");
        // Секреты и заголовки аутентификации не сохраняются.
        String storedPayload = jdbcTemplate.query(
                "SELECT sanitized_payload::text FROM inbound_errors WHERE public_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, publicId);
        assertThat(storedPayload == null ? "" : storedPayload)
                .doesNotContain(WRONG_TOKEN).doesNotContain("X-Service-Token");

        // Оператор видит запись в общем реестре.
        mockMvc.perform(get("/api/operator/inbound-errors").cookie(session(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id").value(org.hamcrest.Matchers.hasItem(publicId.toString())));

        // Повторная обработка в обход аутентификации запрещена.
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/reprocess", publicId),
                        "s06-in-reprocess-" + UUID.randomUUID())
                        .cookie(session(operator)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inbound_error_attempts a JOIN inbound_errors e"
                        + " ON e.id = a.inbound_error_id WHERE e.public_id = ? AND a.outcome = 'SUCCESS'",
                Long.class, publicId)).isZero();

        // Ручное разрешение с обязательной причиной; повтор с той же причиной — без нового события.
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/resolve", publicId),
                        "s06-in-resolve-1-" + UUID.randomUUID())
                        .cookie(session(operator))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Внешний сервис должен переотправить сообщение корректно\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/resolve", publicId),
                        "s06-in-resolve-2-" + UUID.randomUUID())
                        .cookie(session(operator))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"внешний сервис должен переотправить сообщение корректно\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/resolve", publicId),
                        "s06-in-resolve-3-" + UUID.randomUUID())
                        .cookie(session(operator))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Иная причина\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM action_keys k JOIN inbound_errors e ON e.id = k.subject_error_id"
                        + " WHERE e.public_id = ? AND k.action = 'INBOUND_ERROR_RESOLVE'",
                Long.class, publicId))
                .as("повтор разрешения с той же причиной не создаёт второго события")
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT resolve_reason FROM inbound_errors WHERE public_id = ?", String.class, publicId))
                .isEqualTo("Внешний сервис должен переотправить сообщение корректно");
    }

    @Test
    void s06Wp060213_malformedAndUnknownTaskCallbacksAreRecordedWithoutBusinessEffect() throws Exception {
        String operator = login("operator", "operator-password");
        UUID unknownTaskId = UUID.randomUUID();
        String validMessage = successResultMessage(UUID.randomUUID(), unknownTaskId, UUID.randomUUID(), 1,
                utcNow().minusMinutes(3));

        // Повреждённое сообщение с корректным токеном — 400 и запись без business_task_id.
        callback("{this-is-not-json")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        // Корректное сообщение о неизвестном задании — 409 и запись с привязкой к заданию.
        callback(validMessage)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inbound_errors WHERE error_class = 'MALFORMED_PAYLOAD'", Long.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inbound_errors WHERE error_class = 'UNKNOWN_BUSINESS_TASK'"
                        + " AND business_task_id = ?::uuid", Long.class, unknownTaskId.toString()))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT business_task_id IS NULL FROM inbound_errors WHERE error_class = 'MALFORMED_PAYLOAD'",
                Boolean.class)).isTrue();
        // Бизнес-состояние не изменилось до успешной обработки.
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM received_results", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isZero();

        // Реестр доступен оператору; обе записи OPEN с диагностикой.
        mockMvc.perform(get("/api/operator/inbound-errors").cookie(session(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));
    }

    @Test
    void s06Wp060214_reprocessUsesStoredMessageClosesErrorAndIsIdempotent() throws Exception {
        String operator = login("operator", "operator-password");
        UUID taskId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        String message = successResultMessage(resultId, taskId, UUID.randomUUID(), 1, utcNow().minusMinutes(5));

        // Сообщение пришло раньше задания: записано как UNKNOWN_BUSINESS_TASK.
        callback(message).andExpect(status().isConflict());
        UUID publicId = jdbcTemplate.queryForObject(
                "SELECT public_id FROM inbound_errors WHERE error_class = 'UNKNOWN_BUSINESS_TASK'",
                UUID.class);

        // Причина устранена: задание появилось и ждёт результата.
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at)"
                        + " VALUES (?, '00000000-0000-0000-0000-000000000001', 'Появившееся задание',"
                        + " 'Создано после сообщения', ?)", taskId, now);
        jdbcTemplate.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_RESULT', NULL, 1, ?)", taskId, now);

        // Повторная обработка сохранённого сообщения закрывает ошибку и связывает её с заданием.
        String reprocessKey = "s06-in-reprocess-" + UUID.randomUUID();
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/reprocess", publicId), reprocessKey)
                        .cookie(session(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.linkedBusinessTaskId").value(taskId.toString()));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM inbound_errors WHERE public_id = ?", String.class, publicId))
                .isEqualTo("RESOLVED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT result_id FROM received_results WHERE business_task_id = ?", UUID.class, taskId))
                .isEqualTo(resultId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT source FROM received_results WHERE business_task_id = ?", String.class, taskId))
                .isEqualTo("CALLBACK");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT exchange_state FROM delivery_queue WHERE business_task_id = ?",
                String.class, taskId)).isEqualTo("PROCESSING_COMPLETED");

        // Повтор с тем же ключом идемпотентен; новый ключ после разрешения отклонён.
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/reprocess", publicId), reprocessKey)
                        .cookie(session(operator)))
                .andExpect(status().isOk());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?", Long.class, taskId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM inbound_error_attempts a JOIN inbound_errors e"
                        + " ON e.id = a.inbound_error_id WHERE e.public_id = ? AND a.outcome = 'SUCCESS'",
                Long.class, publicId)).isEqualTo(1);
        mockMvc.perform(withKey(post("/api/operator/inbound-errors/{id}/reprocess", publicId),
                        "s06-in-reprocess-late-" + UUID.randomUUID())
                        .cookie(session(operator)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));
    }

    private static OffsetDateTime utcNow() {
        return OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
    }
}
