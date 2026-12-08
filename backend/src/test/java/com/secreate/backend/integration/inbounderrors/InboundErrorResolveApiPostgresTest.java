package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/operator/inbound-errors/{id}/resolve против реального PostgreSQL
 * (П09.4, main-db §6.6): обязательная причина 1..1000 с нормализацией,
 * единственный переход OPEN → RESOLVED, повтор той же причины без нового
 * события, другая причина — 409, ключ идемпотентности защищает от двойного
 * клика, тот же ключ с другим телом — 409. Неаутентифицированная ошибка
 * разрешается вручную (это её единственный путь закрытия).
 */
class InboundErrorResolveApiPostgresTest extends InboundErrorsPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private UUID operatorId;
    private String operatorLogin;

    @BeforeEach
    void setUp() {
        mvc = mvc(service(dataSource));
        operatorLogin = "operator-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
    }

    private UUID insertOpenError() {
        return insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание", "{}", true,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), utcNow());
    }

    private ResultActions resolve(UUID errorId, String key, String body) throws Exception {
        var request = post("/api/operator/inbound-errors/{id}/resolve", errorId)
                .principal(principal(operatorId, operatorLogin, Role.OPERATOR));
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request = request.contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private long actionKeys(UUID errorId) {
        return countRows(jdbc, "SELECT count(*) FROM action_keys k JOIN inbound_errors e"
                + " ON e.id = k.subject_error_id WHERE e.public_id = ?", errorId);
    }

    @Test
    void resolveClosesOpenErrorAndStoresNormalizedReason() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, "resolve-key-1", "{\"reason\":\"  Дубль уже принят   сверкой \"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.reprocessable").value(false))
                .andExpect(jsonPath("$.processingHistory.length()").value(2))
                .andExpect(jsonPath("$.processingHistory[1].action").value("RESOLVED"))
                .andExpect(jsonPath("$.processingHistory[1].actor").value(operatorLogin))
                // Хранится обрезанная по краям причина; нормализация — только в reason_norm.
                .andExpect(jsonPath("$.processingHistory[1].reason").value("Дубль уже принят   сверкой"));

        var row = jdbc.queryForMap("SELECT e.status, e.resolve_reason, e.resolve_reason_norm,"
                + " (e.resolved_by = ?) AS resolved_by_operator, e.resolved_at IS NOT NULL AS has_time,"
                + " e.linked_business_task_id FROM inbound_errors e WHERE e.public_id = ?", operatorId, errorId);
        assertThat(row.get("status")).isEqualTo("RESOLVED");
        assertThat(row.get("resolve_reason")).isEqualTo("Дубль уже принят   сверкой");
        assertThat(row.get("resolve_reason_norm")).isEqualTo("дубль уже принят сверкой");
        assertThat(row.get("resolved_by_operator")).isEqualTo(true);
        assertThat(row.get("has_time")).isEqualTo(true);
        // Ручное разрешение не связывает ошибку с заданием — связь только после успешного reprocess.
        assertThat(row.get("linked_business_task_id")).isNull();

        var key = jdbc.queryForMap("SELECT k.action, k.request_hash FROM action_keys k"
                + " JOIN inbound_errors e ON e.id = k.subject_error_id WHERE e.public_id = ?", errorId);
        assertThat(key.get("action")).isEqualTo("INBOUND_ERROR_RESOLVE");
        assertThat((String) key.get("request_hash")).matches("[0-9a-f]{64}");
        // Ключ не связан с заданием: субъект — входящая ошибка.
        assertThat(countRows(jdbc, "SELECT count(*) FROM action_keys k JOIN inbound_errors e"
                + " ON e.id = k.subject_error_id WHERE e.public_id = ? AND k.subject_task_id IS NULL",
                errorId)).isEqualTo(1);
    }

    @Test
    void missingKeyAndInvalidReasonAreValidationErrorsWithoutKeyConsumption() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, null, "{\"reason\":\"Причина\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
        resolve(errorId, "k".repeat(256), "{\"reason\":\"Причина\"}").andExpect(status().isBadRequest());
        resolve(errorId, "resolve-key-2", null).andExpect(status().isBadRequest());
        resolve(errorId, "resolve-key-2", "{\"reason\":\"   \"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reason"));
        resolve(errorId, "resolve-key-2", "{\"reason\":\"" + "ж".repeat(1001) + "\"}")
                .andExpect(status().isBadRequest());
        resolve(errorId, "resolve-key-2", "broken-json").andExpect(status().isBadRequest());
        resolve(errorId, "resolve-key-2", "{\"reason\":42}").andExpect(status().isBadRequest());

        assertThat(actionKeys(errorId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM inbound_errors WHERE public_id = ?", String.class, errorId))
                .isEqualTo("OPEN");
    }

    @Test
    void unknownAndMalformedErrorIdsAreRejected() throws Exception {
        resolve(UUID.randomUUID(), "resolve-key-3", "{\"reason\":\"Причина\"}")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/operator/inbound-errors/not-a-uuid/resolve")
                        .header("Idempotency-Key", "resolve-key-3")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Причина\"}")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));
    }

    @Test
    void sameKeyReplayReturnsSavedResultWithoutSecondChange() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, "resolve-key-4", "{\"reason\":\"Причина закрытия\"}")
                .andExpect(status().isOk());
        var firstResolvedAt = jdbc.queryForObject(
                "SELECT resolved_at FROM inbound_errors WHERE public_id = ?",
                java.sql.Timestamp.class, errorId);

        // Двойной клик с тем же ключом и телом: тот же ответ, без новых записей.
        resolve(errorId, "resolve-key-4", "{\"reason\":\"Причина закрытия\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));

        assertThat(actionKeys(errorId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT resolved_at FROM inbound_errors WHERE public_id = ?",
                java.sql.Timestamp.class, errorId)).isEqualTo(firstResolvedAt);
    }

    @Test
    void sameKeyWithDifferentReasonIsIdempotencyConflict() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, "resolve-key-5", "{\"reason\":\"Первая причина\"}").andExpect(status().isOk());
        resolve(errorId, "resolve-key-5", "{\"reason\":\"Другая причина\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        assertThat(actionKeys(errorId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT resolve_reason FROM inbound_errors WHERE public_id = ?", String.class, errorId))
                .isEqualTo("Первая причина");
    }

    @Test
    void sameReasonWithNewKeyAddsNoEventAndKeepsFirstResolution() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, "resolve-key-6", "{\"reason\":\"Считать  обработанным\"}").andExpect(status().isOk());
        var firstResolvedAt = jdbc.queryForObject(
                "SELECT resolved_at FROM inbound_errors WHERE public_id = ?",
                java.sql.Timestamp.class, errorId);

        // Та же каноническая причина (регистр/пробелы) с новым ключом — без нового события.
        resolve(errorId, "resolve-key-7", "{\"reason\":\"  считать обработанным \"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.processingHistory.length()").value(2));

        assertThat(actionKeys(errorId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT resolved_at FROM inbound_errors WHERE public_id = ?",
                java.sql.Timestamp.class, errorId)).isEqualTo(firstResolvedAt);
        assertThat(jdbc.queryForObject(
                "SELECT resolve_reason FROM inbound_errors WHERE public_id = ?", String.class, errorId))
                .isEqualTo("Считать  обработанным");
    }

    @Test
    void differentReasonAfterResolvedIsConflict() throws Exception {
        UUID errorId = insertOpenError();

        resolve(errorId, "resolve-key-8", "{\"reason\":\"Первая причина\"}").andExpect(status().isOk());
        resolve(errorId, "resolve-key-9", "{\"reason\":\"Вторая причина\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(jdbc.queryForObject(
                "SELECT resolve_reason FROM inbound_errors WHERE public_id = ?", String.class, errorId))
                .isEqualTo("Первая причина");
        assertThat(actionKeys(errorId)).isEqualTo(1);
    }

    @Test
    void unauthenticatedErrorIsResolvedManually() throws Exception {
        UUID errorId = insertInboundError(jdbc, "UNAUTHENTICATED",
                "Сообщение отклонено: неверный или отсутствующий сервисный токен; тело не сохранено",
                "{}", false, null, null, null, utcNow());

        resolve(errorId, "resolve-key-10", "{\"reason\":\"Внешний сервис отправит сообщение заново\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.errorClass").value("UNAUTHENTICATED"));
        assertThat(jdbc.queryForObject(
                "SELECT status FROM inbound_errors WHERE public_id = ?", String.class, errorId))
                .isEqualTo("RESOLVED");
    }

    @Test
    void anonymousRequestIsUnauthorized() throws Exception {
        UUID errorId = insertOpenError();
        mvc.perform(post("/api/operator/inbound-errors/{id}/resolve", errorId)
                        .header("Idempotency-Key", "resolve-key-11")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Причина\"}"))
                .andExpect(status().isUnauthorized());
        assertThat(actionKeys(errorId)).isZero();
    }
}
