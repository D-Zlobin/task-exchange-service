package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/operator/inbound-errors/{id} против реального PostgreSQL: карточка
 * с очищенным payload, диагностикой без секретов и историей обработки
 * (RECEIVED → попытки → RESOLVED); 400 на не-UUID и 404 на неизвестную запись.
 */
class InboundErrorDetailsApiPostgresTest extends InboundErrorsPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private UUID operatorId;
    private String operatorLogin;
    private UUID initiatorId;

    @BeforeEach
    void setUp() {
        mvc = mvc(service(dataSource));
        operatorLogin = "operator-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
        initiatorId = insertUser(jdbc, "initiator-" + UUID.randomUUID(), Role.INITIATOR);
    }

    @Test
    void cardContainsSanitizedPayloadDiagnosticsAndReceivedHistory() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Задание карточки", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        String payload = successMessage(resultId, taskId, operationId, 7, utcNow().minusSeconds(60));
        UUID publicId = insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание " + taskId, payload, true,
                taskId, operationId, resultId, utcNow().minusSeconds(30));

        mvc.perform(get("/api/operator/inbound-errors/{id}", publicId)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(publicId.toString()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.errorClass").value("UNKNOWN_BUSINESS_TASK"))
                .andExpect(jsonPath("$.businessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.operationId").value(operationId.toString()))
                .andExpect(jsonPath("$.resultId").value(resultId.toString()))
                .andExpect(jsonPath("$.reprocessable").value(true))
                .andExpect(jsonPath("$.sanitizedPayload.resultId").value(resultId.toString()))
                .andExpect(jsonPath("$.sanitizedPayload.outcome").value("SUCCESS"))
                .andExpect(jsonPath("$.sanitizedPayload.payload.sum").value(42))
                .andExpect(jsonPath("$.diagnostics").value("Сообщение ссылается на неизвестное задание " + taskId))
                .andExpect(jsonPath("$.linkedBusinessTaskId").value(nullValue()))
                .andExpect(jsonPath("$.processingHistory.length()").value(1))
                .andExpect(jsonPath("$.processingHistory[0].action").value("RECEIVED"))
                .andExpect(jsonPath("$.processingHistory[0].actor").value("SYSTEM"))
                .andExpect(jsonPath("$.processingHistory[0].at").exists());
    }

    @Test
    void cardOfResolvedErrorContainsResolvedHistoryEntry() throws Exception {
        UUID publicId = insertInboundError(jdbc, "UNAUTHENTICATED",
                "Сообщение отклонено: неверный или отсутствующий сервисный токен; тело не сохранено",
                "{}", false, null, null, null, utcNow().minusSeconds(30));
        jdbc.update("UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?, resolved_at = ?,"
                        + " resolve_reason = 'Источник заблокирован', resolve_reason_norm = 'источник заблокирован'"
                        + " WHERE public_id = ?",
                operatorId, Timestamp.from(utcNow().toInstant()), publicId);

        mvc.perform(get("/api/operator/inbound-errors/{id}", publicId)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.errorClass").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.reprocessable").value(false))
                .andExpect(jsonPath("$.processingHistory.length()").value(2))
                .andExpect(jsonPath("$.processingHistory[1].action").value("RESOLVED"))
                .andExpect(jsonPath("$.processingHistory[1].actor").value(operatorLogin))
                .andExpect(jsonPath("$.processingHistory[1].reason").value("Источник заблокирован"));
    }

    @Test
    void cardDoesNotExposeSecretsOrInternalIds() throws Exception {
        UUID publicId = insertInboundError(jdbc, "MALFORMED_PAYLOAD", "Повреждённое сообщение",
                "{\"unparseable\":true,\"rawPreview\":\"not-a-json\"}", true,
                null, null, null, utcNow());
        Long internalId = jdbc.queryForObject(
                "SELECT id FROM inbound_errors WHERE public_id = ?", Long.class, publicId);

        String body = mvc.perform(get("/api/operator/inbound-errors/{id}", publicId)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(body)
                .doesNotContain("X-Service-Token", "password", "token")
                .doesNotContain("\"id\":" + internalId);
    }

    @Test
    void unknownAndMalformedIdsAreRejected() throws Exception {
        var principal = principal(operatorId, operatorLogin, Role.OPERATOR);

        mvc.perform(get("/api/operator/inbound-errors/{id}", UUID.randomUUID()).principal(principal))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/api/operator/inbound-errors/not-a-uuid").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));
    }

    @Test
    void anonymousRequestIsUnauthorized() throws Exception {
        mvc.perform(get("/api/operator/inbound-errors/{id}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
