package com.secreate.backend.operator.read;

import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/operator/tasks/{id}/operations против реального PostgreSQL:
 * журнал физических отправок с новым operation_id на каждую попытку,
 * correlation ID, запросом, ответом или ошибкой и длительностью; класс
 * ошибки отображается в контрактный исход операции; 404 для чужого
 * идентификатора, whitelist сортировки и пагинация.
 */
class OperatorTaskOperationsApiPostgresTest extends OperatorReadPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private String operatorLogin;
    private UUID operatorId;
    private UUID initiatorId;

    @BeforeEach
    void setUp() {
        mvc = readMvc(readService(dataSource));
        operatorLogin = "operator-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
        initiatorId = insertUser(jdbc, "init-" + UUID.randomUUID(), Role.INITIATOR);
    }

    @Test
    void operationsJournalShowsEveryAttemptWithOutcomeMapping() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Журнал операций", "несколько физических отправок");
        OffsetDateTime base = utcNow().minus(20, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS);
        UUID timeoutCorrelation = UUID.randomUUID();
        insertDeliveryOperation(jdbc, task, 1, "SCHEDULER", null, base,
                "{\"businessTaskId\":\"" + task + "\",\"title\":\"Журнал операций\"}",
                "NO_RESPONSE", null, "TIMEOUT", "Таймаут ответа внешнего сервиса", 5000L, timeoutCorrelation);
        insertDeliveryOperation(jdbc, task, 2, "SCHEDULER", null, base.plus(1, ChronoUnit.MINUTES),
                "{\"attempt\":2}", "503", "{\"error\":\"unavailable\"}",
                "TEMPORARY_UNAVAILABLE", "Внешний сервис временно недоступен", 87L, UUID.randomUUID());
        insertDeliveryOperation(jdbc, task, 3, "MANUAL_RETRY", operatorId, base.plus(2, ChronoUnit.MINUTES),
                "{\"attempt\":3}", "422", "{\"error\":\"content rejected\"}",
                "PERMANENT_CONTENT_REJECT", "Внешний сервис отклонил содержимое", 42L, UUID.randomUUID());
        UUID acceptedId = insertDeliveryOperation(jdbc, task, 4, "SCHEDULER", null,
                base.plus(3, ChronoUnit.MINUTES), "{\"attempt\":4}", "ACCEPTED",
                "{\"accepted\":true}", null, null, 150L, UUID.randomUUID());

        // По умолчанию — startedAt,desc: свежая попытка первая.
        mvc.perform(get("/api/operator/tasks/" + task + "/operations")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(4))
                .andExpect(jsonPath("$.content[0].outcome").value("ACCEPTED"))
                .andExpect(jsonPath("$.content[0].errorMessage").value(nullValue()))
                .andExpect(jsonPath("$.content[0].responsePayload.accepted").value(true))
                .andExpect(jsonPath("$.content[1].outcome").value("PERMANENT_REJECTION"))
                .andExpect(jsonPath("$.content[1].errorMessage").value("Внешний сервис отклонил содержимое"))
                .andExpect(jsonPath("$.content[2].outcome").value("TEMPORARY_ERROR"))
                .andExpect(jsonPath("$.content[3].outcome").value("TEMPORARY_ERROR"))
                .andExpect(jsonPath("$.content[3].correlationId").value(timeoutCorrelation.toString()));

        mvc.perform(get("/api/operator/tasks/" + task + "/operations").param("sort", "startedAt,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].operationId").isString())
                .andExpect(jsonPath("$.content[0].businessTaskId").value(task.toString()))
                .andExpect(jsonPath("$.content[0].correlationId").value(timeoutCorrelation.toString()))
                .andExpect(jsonPath("$.content[0].durationMs").value(5000))
                .andExpect(jsonPath("$.content[0].errorMessage").value("Таймаут ответа внешнего сервиса"))
                .andExpect(jsonPath("$.content[0].requestPayload.title").value("Журнал операций"))
                .andExpect(jsonPath("$.content[0].responsePayload").value(nullValue()))
                .andExpect(jsonPath("$.content[0].startedAt").isString())
                .andExpect(jsonPath("$.content[0].finishedAt").isString())
                .andExpect(jsonPath("$.content[3].operationId").value(acceptedId.toString()))
                .andExpect(jsonPath("$.content[3].durationMs").value(150));
    }

    @Test
    void finishedAtIsStartedPlusDuration() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Длительность", "finishedAt = startedAt + durationMs");
        OffsetDateTime sentAt = utcNow().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MILLIS);
        insertDeliveryOperation(jdbc, task, 1, "SCHEDULER", null, sentAt, "{}",
                "ACCEPTED", "{\"accepted\":true}", null, null, 1500L, UUID.randomUUID());

        String body = mvc.perform(get("/api/operator/tasks/" + task + "/operations")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body)
                .contains("\"startedAt\":\"" + sentAt.toString().substring(0, 19))
                .contains("\"finishedAt\":\"" + sentAt.plus(1500, ChronoUnit.MILLIS).toString().substring(0, 19));
    }

    @Test
    void operationsArePaginated() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Пагинация операций", "три попытки");
        OffsetDateTime base = utcNow().minus(10, ChronoUnit.MINUTES);
        for (int i = 1; i <= 3; i++) {
            insertDeliveryOperation(jdbc, task, i, "SCHEDULER", null, base.plus(i, ChronoUnit.SECONDS),
                    "{}", "ACCEPTED", "{}", null, null, 10L, UUID.randomUUID());
        }

        mvc.perform(get("/api/operator/tasks/" + task + "/operations")
                        .param("page", "1").param("size", "2")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(1));
    }

    @Test
    void unknownTaskAndBadParamsGiveErrors() throws Exception {
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID() + "/operations")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/operator/tasks/bad-id/operations")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));

        UUID task = insertTask(jdbc, initiatorId, "Проверка сортировки", "недопустимое поле");
        mvc.perform(get("/api/operator/tasks/" + task + "/operations").param("sort", "attemptNo,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
    }

    @Test
    void missingPrincipalGives401() throws Exception {
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID() + "/operations"))
                .andExpect(status().isUnauthorized());
    }
}
