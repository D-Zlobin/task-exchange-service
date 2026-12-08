package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/operator/inbound-errors против реального PostgreSQL: общий реестр
 * содержит записи всех классов, включая сообщения без business_task_id;
 * фильтры состояния/класса/идентификатора/поиска, whitelist сортировки,
 * пагинация и 400 на неверные параметры. Проверки контента скоупятся
 * уникальным маркером диагностики, чтобы разделяемый контейнер не влиял на
 * выборки.
 */
class InboundErrorListApiPostgresTest extends InboundErrorsPostgresTestBase {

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
    void registryContainsAllClassesIncludingErrorWithoutTaskId() throws Exception {
        String marker = "маркер-" + UUID.randomUUID();
        UUID taskId = insertTask(jdbc, initiatorId, "Задание реестра", "PENDING_RESULT");
        OffsetDateTime now = utcNow();
        insertInboundError(jdbc, "MALFORMED_PAYLOAD", marker + " повреждённое",
                "{\"unparseable\":true,\"rawPreview\":\"{\\\"broken\"}", true,
                null, null, null, now.minusSeconds(40));
        insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK", marker + " неизвестное задание",
                "{}", true, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), now.minusSeconds(30));
        insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE", marker + " временный сбой",
                "{}", true, taskId, UUID.randomUUID(), UUID.randomUUID(), now.minusSeconds(20));
        insertInboundError(jdbc, "UNAUTHENTICATED", marker + " без токена",
                "{}", false, null, null, null, now.minusSeconds(10));

        mvc.perform(get("/api/operator/inbound-errors").param("query", marker)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(4))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.content.length()").value(4))
                // Сортировка по умолчанию — createdAt,desc (хронология получения).
                .andExpect(jsonPath("$.content[0].errorClass").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.content[0].reprocessable").value(false))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(nullValue()))
                .andExpect(jsonPath("$.content[1].errorClass").value("TEMPORARILY_UNPROCESSABLE"))
                .andExpect(jsonPath("$.content[1].businessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.content[2].errorClass").value("UNKNOWN_BUSINESS_TASK"))
                .andExpect(jsonPath("$.content[3].errorClass").value("MALFORMED_PAYLOAD"))
                .andExpect(jsonPath("$.content[3].businessTaskId").value(nullValue()))
                .andExpect(jsonPath("$.content[3].operationId").value(nullValue()))
                .andExpect(jsonPath("$.content[3].resultId").value(nullValue()))
                .andExpect(jsonPath("$.content[3].status").value("OPEN"))
                .andExpect(jsonPath("$.content[3].reprocessable").value(true))
                .andExpect(jsonPath("$.content[3].message").value(marker + " повреждённое"))
                .andExpect(jsonPath("$.content[3].receivedAt").exists())
                .andExpect(jsonPath("$.content[3].id").exists());
    }

    @Test
    void filtersByStatusErrorClassAndBusinessTaskId() throws Exception {
        String marker = "фильтр-" + UUID.randomUUID();
        UUID taskA = insertTask(jdbc, initiatorId, "Задание А", "PENDING_RESULT");
        UUID taskB = insertTask(jdbc, initiatorId, "Задание Б", "PENDING_RESULT");
        UUID openA = insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK", marker + " открытая А",
                "{}", true, taskA, null, null, utcNow().minusSeconds(30));
        UUID resolvedB = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE", marker + " решённая Б",
                "{}", true, taskB, null, null, utcNow().minusSeconds(20));
        jdbc.update("UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?, resolved_at = ?,"
                        + " resolve_reason = 'Разобрано вручную', resolve_reason_norm = 'разобрано вручную'"
                        + " WHERE public_id = ?",
                operatorId, java.sql.Timestamp.from(utcNow().toInstant()), resolvedB);

        // Фильтр состояния.
        mvc.perform(get("/api/operator/inbound-errors").param("query", marker).param("status", "RESOLVED")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].status").value("RESOLVED"))
                .andExpect(jsonPath("$.content[0].reprocessable").value(false));

        // Фильтр класса.
        mvc.perform(get("/api/operator/inbound-errors").param("query", marker)
                        .param("errorClass", "UNKNOWN_BUSINESS_TASK")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].errorClass").value("UNKNOWN_BUSINESS_TASK"));

        // Фильтр идентификатора задания.
        mvc.perform(get("/api/operator/inbound-errors").param("businessTaskId", taskA.toString())
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(openA.toString()));
    }

    @Test
    void querySearchesIdentifiersAndDiagnostics() throws Exception {
        String marker = "поиск-" + UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK", marker + " с результатом",
                "{}", true, UUID.randomUUID(), null, resultId, utcNow());

        // Поиск по подстроке диагностики.
        mvc.perform(get("/api/operator/inbound-errors").param("query", marker + " с результатом")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        // Поиск по фрагменту идентификатора результата.
        mvc.perform(get("/api/operator/inbound-errors")
                        .param("query", resultId.toString().substring(0, 13))
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].resultId").value(resultId.toString()));
    }

    @Test
    void sortWhitelistAndPaginationAreExact() throws Exception {
        String marker = "сортировка-" + UUID.randomUUID();
        OffsetDateTime base = utcNow().minusSeconds(120);
        UUID first = insertInboundError(jdbc, "MALFORMED_PAYLOAD", marker + " 1", "{}", true,
                null, null, null, base);
        UUID second = insertInboundError(jdbc, "MALFORMED_PAYLOAD", marker + " 2", "{}", true,
                null, null, null, base.plusSeconds(10));
        UUID third = insertInboundError(jdbc, "MALFORMED_PAYLOAD", marker + " 3", "{}", true,
                null, null, null, base.plusSeconds(20));

        mvc.perform(get("/api/operator/inbound-errors").param("query", marker)
                        .param("sort", "receivedAt,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(first.toString()))
                .andExpect(jsonPath("$.content[1].id").value(second.toString()))
                .andExpect(jsonPath("$.content[2].id").value(third.toString()));

        // Контрактный псевдоним createdAt работает как хронология получения.
        mvc.perform(get("/api/operator/inbound-errors").param("query", marker)
                        .param("sort", "createdAt,desc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(third.toString()));

        mvc.perform(get("/api/operator/inbound-errors").param("query", marker)
                        .param("sort", "receivedAt,asc").param("page", "1").param("size", "2")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(third.toString()));
    }

    @Test
    void invalidParametersAreValidationErrors() throws Exception {
        var principal = principal(operatorId, operatorLogin, Role.OPERATOR);

        mvc.perform(get("/api/operator/inbound-errors").param("status", "CLOSED").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("status"));
        mvc.perform(get("/api/operator/inbound-errors").param("errorClass", "BOGUS").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("errorClass"));
        mvc.perform(get("/api/operator/inbound-errors").param("businessTaskId", "not-a-uuid")
                        .principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("businessTaskId"));
        mvc.perform(get("/api/operator/inbound-errors").param("query", "ж".repeat(256)).principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("query"));
        mvc.perform(get("/api/operator/inbound-errors").param("page", "-1").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));
        mvc.perform(get("/api/operator/inbound-errors").param("size", "0").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));
        mvc.perform(get("/api/operator/inbound-errors").param("size", "101").principal(principal))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/operator/inbound-errors").param("sort", "diagnostic,desc").principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
        mvc.perform(get("/api/operator/inbound-errors").param("sort", "receivedAt,sideways")
                        .principal(principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
    }

    @Test
    void anonymousRequestIsUnauthorized() throws Exception {
        mvc.perform(get("/api/operator/inbound-errors"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void errorResponsesContainNoStackTrace() throws Exception {
        String body = mvc.perform(get("/api/operator/inbound-errors").param("status", "CLOSED")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(body)
                .doesNotContain("Exception", "stackTrace", "at com.secreate");
    }
}
