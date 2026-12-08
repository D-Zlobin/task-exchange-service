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
 * GET /api/operator/tasks/{id}/results против реального PostgreSQL:
 * хронология всех входящих сообщений строго в монотонном порядке получения
 * (receiveSeq ASC), включая дубли result_id и сообщения с более ранним
 * occurredAt; канал CALLBACK/RECONCILIATION; 404 и пагинация.
 */
class OperatorTaskResultsApiPostgresTest extends OperatorReadPostgresTestBase {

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
    void resultsFollowReceiveOrderIncludingDuplicatesAndOlderOccurredAt() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Хронология результатов", "дубли и старый occurredAt");
        UUID operationId = insertDeliveryOperation(jdbc, task, 1, "SCHEDULER", null, utcNow(), "{}",
                "ACCEPTED", "{\"accepted\":true}", null, null, 100L, UUID.randomUUID());
        UUID duplicatedResultId = UUID.randomUUID();
        OffsetDateTime occurred = utcNow().minus(30, ChronoUnit.MINUTES);

        // 1. Первый успешный результат.
        var first = receiveResult(jdbc, task, duplicatedResultId, operationId, "EXECUTION", "SUCCESS",
                "{\"sum\":42}", null, occurred, utcNow().minus(3, ChronoUnit.MINUTES), "CALLBACK", null);
        // 2. Дубль того же result_id — отдельная запись с новым receiveSeq.
        var duplicate = receiveResult(jdbc, task, duplicatedResultId, operationId, "EXECUTION", "SUCCESS",
                "{\"sum\":42}", null, occurred, utcNow().minus(2, ChronoUnit.MINUTES), "CALLBACK", null);
        // 3. Поздно доставленное сообщение с более ранним occurredAt — всё равно последнее.
        var late = receiveResult(jdbc, task, UUID.randomUUID(), operationId, "EXECUTION", "FAILURE",
                null, "Внешняя ошибка исполнения", occurred.minus(10, ChronoUnit.MINUTES), utcNow(), "CALLBACK", null);

        mvc.perform(get("/api/operator/tasks/" + task + "/results")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.content[0].resultId").value(duplicatedResultId.toString()))
                .andExpect(jsonPath("$.content[0].receiveSeq").value((int) first.receiveSequence()))
                .andExpect(jsonPath("$.content[0].outcome").value("SUCCESS"))
                .andExpect(jsonPath("$.content[0].payload.sum").value(42))
                .andExpect(jsonPath("$.content[0].operationId").value(operationId.toString()))
                .andExpect(jsonPath("$.content[0].channel").value("CALLBACK"))
                .andExpect(jsonPath("$.content[1].resultId").value(duplicatedResultId.toString()))
                .andExpect(jsonPath("$.content[1].receiveSeq").value((int) duplicate.receiveSequence()))
                .andExpect(jsonPath("$.content[2].receiveSeq").value((int) late.receiveSequence()))
                .andExpect(jsonPath("$.content[2].outcome").value("FAILURE"))
                .andExpect(jsonPath("$.content[2].payload").value(nullValue()))
                .andExpect(jsonPath("$.content[2].occurredAt").isString())
                .andExpect(jsonPath("$.content[2].receivedAt").isString());

        // receiveSeq строго возрастает, несмотря на обратный occurredAt третьего сообщения.
        org.assertj.core.api.Assertions.assertThat(late.receiveSequence())
                .isGreaterThan(duplicate.receiveSequence());
    }

    @Test
    void reconciliationChannelAndCorrectedResultWithoutOperation() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Сверка и исправленный", "канал RECONCILIATION");
        UUID runId = insertReconciliationRun(jdbc, null);
        receiveResult(jdbc, task, UUID.randomUUID(), null, "EXECUTION", "SUCCESS",
                "{\"recovered\":true}", null, utcNow().minus(1, ChronoUnit.HOURS), utcNow(), "RECONCILIATION", runId);
        receiveResult(jdbc, task, UUID.randomUUID(), null, "CORRECTED", "SUCCESS",
                "{\"corrected\":true}", null, utcNow(), utcNow(), "CALLBACK", null);

        mvc.perform(get("/api/operator/tasks/" + task + "/results")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[0].channel").value("RECONCILIATION"))
                .andExpect(jsonPath("$.content[0].operationId").value(nullValue()))
                .andExpect(jsonPath("$.content[0].payload.recovered").value(true))
                .andExpect(jsonPath("$.content[1].channel").value("CALLBACK"))
                .andExpect(jsonPath("$.content[1].operationId").value(nullValue()));
    }

    @Test
    void resultsArePaginatedInReceiveOrder() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Пагинация результатов", "пять сообщений");
        for (int i = 0; i < 5; i++) {
            receiveResult(jdbc, task, UUID.randomUUID(), null, "EXECUTION", "SUCCESS",
                    "{\"n\":" + i + "}", null, utcNow(), utcNow(), "CALLBACK", null);
        }

        mvc.perform(get("/api/operator/tasks/" + task + "/results")
                        .param("page", "1").param("size", "2")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(5))
                .andExpect(jsonPath("$.totalPages").value(3))
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].payload.n").value(2))
                .andExpect(jsonPath("$.content[1].payload.n").value(3));
    }

    @Test
    void unknownTaskSortParamAndMissingPrincipalGiveErrors() throws Exception {
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID() + "/results")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        // Порядок журнала зафиксирован контрактом: параметр sort отклоняется.
        UUID task = insertTask(jdbc, initiatorId, "Фиксированный порядок", "sort не поддержан");
        mvc.perform(get("/api/operator/tasks/" + task + "/results").param("sort", "occurredAt,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));

        mvc.perform(get("/api/operator/tasks/" + task + "/results"))
                .andExpect(status().isUnauthorized());
    }
}
