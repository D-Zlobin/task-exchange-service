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
 * GET /api/operator/tasks против реального PostgreSQL: оператор видит все
 * задания с техническими полями, фильтры очереди проблем (состояние обмена,
 * фактический исход, класс ошибки, инициатор, период, поиск), whitelist
 * сортировки, точная пагинация и 400 на неверные параметры.
 */
class OperatorTaskListApiPostgresTest extends OperatorReadPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private String operatorLogin;
    private UUID operatorId;

    @BeforeEach
    void setUp() {
        mvc = readMvc(readService(dataSource));
        operatorLogin = "operator-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
    }

    @Test
    void operatorSeesAllTasksWithTechnicalFields() throws Exception {
        String initiatorA = "init-a-" + UUID.randomUUID();
        String initiatorB = "init-b-" + UUID.randomUUID();
        UUID initiatorAId = insertUser(jdbc, initiatorA, Role.INITIATOR);
        UUID initiatorBId = insertUser(jdbc, initiatorB, Role.INITIATOR);
        OffsetDateTime nextAttempt = utcNow().plus(2, ChronoUnit.MINUTES);
        UUID pending = insertTask(jdbc, initiatorAId, "Ждёт повтора", "временная ошибка доставки");
        updateQueue(jdbc, pending, "PENDING_RETRY", "TEMPORARY", 3, nextAttempt);
        UUID closed = insertTask(jdbc, initiatorBId, "Закрыто оператором", "ручное закрытие без результата");
        updateQueue(jdbc, closed, "MANUALLY_CLOSED", null, 5, null);
        insertManualClose(jdbc, closed, operatorId, "Внешний сервис недоступен", utcNow());

        mvc.perform(get("/api/operator/tasks").param("initiator", initiatorA)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(pending.toString()))
                .andExpect(jsonPath("$.content[0].title").value("Ждёт повтора"))
                .andExpect(jsonPath("$.content[0].initiatorLogin").value(initiatorA))
                .andExpect(jsonPath("$.content[0].exchangeState").value("PENDING_RETRY"))
                .andExpect(jsonPath("$.content[0].actualOutcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.content[0].errorClass").value("TEMPORARY"))
                .andExpect(jsonPath("$.content[0].attemptCount").value(3))
                .andExpect(jsonPath("$.content[0].manuallyClosed").value(false));

        // Оператор видит и чужие задания: реестр общий, без фильтра инициатора.
        mvc.perform(get("/api/operator/tasks").param("query", "Закрыто оператором")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(closed.toString()))
                .andExpect(jsonPath("$.content[0].exchangeState").value("MANUALLY_CLOSED"))
                .andExpect(jsonPath("$.content[0].manuallyClosed").value(true))
                .andExpect(jsonPath("$.content[0].errorClass").doesNotExist())
                .andExpect(jsonPath("$.content[0].nextAttemptAt").value(nullValue()));
    }

    @Test
    void problemQueueFiltersByStateOutcomeAndErrorClass() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID actionRequired = insertTask(jdbc, initiatorId, "Постоянная ошибка", "отклонено содержимое");
        updateQueue(jdbc, actionRequired, "ACTION_REQUIRED", "PERMANENT_CONTENT", 1, null);
        UUID temporary = insertTask(jdbc, initiatorId, "Временная ошибка", "таймауты");
        updateQueue(jdbc, temporary, "PENDING_RETRY", "TEMPORARY", 7, utcNow().plus(1, ChronoUnit.MINUTES));
        UUID failedExecution = insertTask(jdbc, initiatorId, "Ошибка исполнения", "фактический сбой");
        var stored = receiveResult(jdbc, failedExecution, UUID.randomUUID(), null, "EXECUTION", "FAILURE",
                null, "Внешняя система не смогла выполнить задание", utcNow(), utcNow(), "CALLBACK", null);
        makeActual(jdbc, failedExecution, stored.id());
        updateQueue(jdbc, failedExecution, "PROCESSING_COMPLETED", null, 1, null);

        // Очередь проблем: состояние «Требует действия» + постоянная ошибка.
        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("exchangeState", "ACTION_REQUIRED")
                        .param("errorClass", "PERMANENT_CONTENT")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(actionRequired.toString()));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("actualOutcome", "FAILURE")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(failedExecution.toString()))
                .andExpect(jsonPath("$.content[0].actualOutcome").value("FAILURE"));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("errorClass", "TEMPORARY")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(temporary.toString()));
    }

    @Test
    void querySearchesTitleAndDescriptionLiterally() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        insertTask(jdbc, initiatorId, "Отчёт 100% готов", "обычное описание");
        insertTask(jdbc, initiatorId, "Другое задание", "тут есть 100% совпадение в описании");
        insertTask(jdbc, initiatorId, "Никакого совпадения", "ничего особенного");

        // % в поисковой строке — литерал, а не wildcard LIKE.
        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("query", "100%")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("query", "особенного")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].title").value("Никакого совпадения"));
    }

    @Test
    void fromToFilterByCreationTime() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = utcNow().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        UUID old = insertTask(jdbc, initiatorId, "Старое", "создано раньше периода");
        UUID inPeriod = insertTask(jdbc, initiatorId, "В периоде", "создано внутри периода");
        setCreatedAt(jdbc, old, base);
        setCreatedAt(jdbc, inPeriod, base.plus(5, ChronoUnit.MINUTES));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("from", base.plus(2, ChronoUnit.MINUTES).toString())
                        .param("to", base.plus(8, ChronoUnit.MINUTES).toString())
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].businessTaskId").value(inPeriod.toString()));

        mvc.perform(get("/api/operator/tasks")
                        .param("from", base.plus(8, ChronoUnit.MINUTES).toString())
                        .param("to", base.toString())
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));
    }

    @Test
    void sortUsesWhitelistAndRejectsUnknownFields() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = utcNow().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        UUID first = insertTask(jdbc, initiatorId, "Первое", "создано первым");
        UUID second = insertTask(jdbc, initiatorId, "Второе", "создано вторым");
        setCreatedAt(jdbc, first, base);
        setCreatedAt(jdbc, second, base.plus(1, ChronoUnit.MINUTES));
        updateQueue(jdbc, first, "PENDING_SEND", null, 9, null);
        updateQueue(jdbc, second, "PENDING_SEND", null, 2, null);

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("sort", "createdAt,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].businessTaskId").value(first.toString()))
                .andExpect(jsonPath("$.content[1].businessTaskId").value(second.toString()));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("sort", "attemptCount,desc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].businessTaskId").value(first.toString()))
                .andExpect(jsonPath("$.content[1].businessTaskId").value(second.toString()));

        // По умолчанию — createdAt,desc.
        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].businessTaskId").value(second.toString()));

        mvc.perform(get("/api/operator/tasks")
                        .param("sort", "title;DROP TABLE tasks,desc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));

        mvc.perform(get("/api/operator/tasks")
                        .param("sort", "createdAt,sideways")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
    }

    @Test
    void paginationIsExact() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = utcNow().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        for (int i = 0; i < 25; i++) {
            UUID taskId = insertTask(jdbc, initiatorId, "Задание " + i, "пагинация");
            setCreatedAt(jdbc, taskId, base.plus(i, ChronoUnit.SECONDS));
        }

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("sort", "createdAt,asc")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(25))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.content.length()").value(20))
                .andExpect(jsonPath("$.content[0].title").value("Задание 0"));

        mvc.perform(get("/api/operator/tasks")
                        .param("initiator", initiator)
                        .param("sort", "createdAt,asc")
                        .param("page", "1")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.content.length()").value(5))
                .andExpect(jsonPath("$.content[0].title").value("Задание 20"));

        mvc.perform(get("/api/operator/tasks").param("size", "101")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));

        mvc.perform(get("/api/operator/tasks").param("page", "-1")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));
    }

    @Test
    void invalidFilterValuesGive400() throws Exception {
        mvc.perform(get("/api/operator/tasks").param("exchangeState", "BROKEN")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("exchangeState"));

        mvc.perform(get("/api/operator/tasks").param("actualOutcome", "MAYBE")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("actualOutcome"));

        mvc.perform(get("/api/operator/tasks").param("errorClass", "FATAL")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("errorClass"));

        mvc.perform(get("/api/operator/tasks").param("from", "вчера")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));

        String tooLong = "x".repeat(256);
        mvc.perform(get("/api/operator/tasks").param("query", tooLong)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("query"));
    }

    @Test
    void missingPrincipalGives401() throws Exception {
        mvc.perform(get("/api/operator/tasks"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }
}
