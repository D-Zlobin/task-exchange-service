package com.secreate.backend.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/reports/executions против реального PostgreSQL: критерий
 * актуального успеха (только outcome=SUCCESS записи, на которую указывает
 * tasks.latest_received_result_id), смена актуального результата, поздний
 * успех после ручного закрытия, дубли получений, серверное владение для
 * инициатора, общий отчёт оператора и руководителя, фильтры периода и
 * инициатора, whitelist сортировки, пагинация и валидация параметров.
 */
class ExecutionReportApiPostgresTest extends ExecutionReportPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = reportMvc(reportService(dataSource));
    }

    @Test
    void includesOnlyTasksWithActualSuccess() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        OffsetDateTime base = seconds(utcNow().minus(30, ChronoUnit.MINUTES));

        // Успех: актуальная запись SUCCESS — единственная строка отчёта.
        UUID succeeded = insertTask(jdbc, initiatorId, "Успешное задание", "фактический успех");
        receiveActualSuccess(jdbc, succeeded, base, base.plus(1, ChronoUnit.MINUTES));

        // Приём без результата успехом не является.
        UUID acceptedOnly = insertTask(jdbc, initiatorId, "Только приём", "зелёный приём без результата");
        confirmAcceptance(jdbc, acceptedOnly, utcNow());

        // Ручное закрытие без фактического успеха не включается.
        UUID closedOnly = insertTask(jdbc, initiatorId, "Закрыто без факта", "ручное закрытие");
        insertManualClose(jdbc, closedOnly, operatorId, "Безнадёжно", base);

        // Полученный успех, не являющийся актуальным, не включается: указатель
        // стоит на более поздней ошибке исполнения.
        UUID staleSuccess = insertTask(jdbc, initiatorId, "Успех заменён ошибкой", "исправленный результат");
        receiveResult(jdbc, staleSuccess, UUID.randomUUID(), "SUCCESS", base, base.plus(1, ChronoUnit.MINUTES));
        var failure = receiveResult(jdbc, staleSuccess, UUID.randomUUID(), "FAILURE",
                base.plus(2, ChronoUnit.MINUTES), base.plus(3, ChronoUnit.MINUTES));
        makeActual(jdbc, staleSuccess, failure.id());

        JsonNode page = performJson(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        assertEquals(List.of(succeeded.toString()), reportIds(page));
        assertEquals(1, page.get("totalElements").asLong());
        JsonNode item = page.get("content").get(0);
        assertEquals("Успешное задание", item.get("title").asText());
        assertEquals(initiator, item.get("initiatorLogin").asText());
        assertEquals(base.toInstant(), OffsetDateTime.parse(item.get("occurredAt").asText()).toInstant());
        assertEquals(base.plus(1, ChronoUnit.MINUTES).toInstant(),
                OffsetDateTime.parse(item.get("succeededAt").asText()).toInstant());
        assertFalse(item.get("manualClosePreceded").asBoolean());
        assertTrue(item.get("manualClosedAt").isNull());
        assertTrue(item.get("manualCloseReason").isNull());
    }

    @Test
    void actualResultSwitchExcludesTaskUntilNewSuccess() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID task = insertTask(jdbc, initiatorId, "Смена актуального результата", "П12");
        var caller = principal(initiatorId, initiator, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(20, ChronoUnit.MINUTES));

        var success = receiveActualSuccess(jdbc, task, base, base.plus(1, ChronoUnit.MINUTES));
        assertEquals(List.of(task.toString()), reportIds(performJson(mvc, caller, null)));

        // Актуальная ошибка исполнения после прежнего успеха исключает задание.
        var failure = receiveResult(jdbc, task, UUID.randomUUID(), "FAILURE",
                base.plus(2, ChronoUnit.MINUTES), base.plus(3, ChronoUnit.MINUTES));
        makeActual(jdbc, task, failure.id());
        JsonNode excluded = performJson(mvc, caller, null);
        assertEquals(0, excluded.get("totalElements").asLong());
        assertEquals(0, excluded.get("content").size());

        // Новый успех возвращает задание с данными именно актуальной записи.
        var secondSuccess = receiveActualSuccess(jdbc, task, base.plus(4, ChronoUnit.MINUTES),
                base.plus(5, ChronoUnit.MINUTES));
        JsonNode reincluded = performJson(mvc, caller, null);
        assertEquals(List.of(task.toString()), reportIds(reincluded));
        JsonNode item = reincluded.get("content").get(0);
        assertEquals(base.plus(4, ChronoUnit.MINUTES).toInstant(),
                OffsetDateTime.parse(item.get("occurredAt").asText()).toInstant());
        assertEquals(base.plus(5, ChronoUnit.MINUTES).toInstant(),
                OffsetDateTime.parse(item.get("succeededAt").asText()).toInstant());
        assertTrue(success.id() != secondSuccess.id());
    }

    @Test
    void lateSuccessAfterManualCloseKeepsCloseData() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        UUID task = insertTask(jdbc, initiatorId, "Поздний успех", "П11");
        OffsetDateTime base = seconds(utcNow().minus(15, ChronoUnit.MINUTES));

        // Оператор закрывает задание без полученного результата.
        insertManualClose(jdbc, task, operatorId, "Внешний сервис молчит", base);
        JsonNode closedOnly = performJson(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        assertEquals(0, closedOnly.get("totalElements").asLong());

        // Поздний успех после закрытия включается с признаком и данными закрытия.
        receiveActualSuccess(jdbc, task, base.plus(1, ChronoUnit.MINUTES), base.plus(2, ChronoUnit.MINUTES));
        JsonNode page = performJson(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        assertEquals(List.of(task.toString()), reportIds(page));
        JsonNode item = page.get("content").get(0);
        assertTrue(item.get("manualClosePreceded").asBoolean());
        assertEquals(base.toInstant(), OffsetDateTime.parse(item.get("manualClosedAt").asText()).toInstant());
        assertEquals("Внешний сервис молчит", item.get("manualCloseReason").asText());
        assertEquals(base.plus(2, ChronoUnit.MINUTES).toInstant(),
                OffsetDateTime.parse(item.get("succeededAt").asText()).toInstant());
    }

    @Test
    void duplicateDeliveriesDoNotDuplicateReportRows() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID task = insertTask(jdbc, initiatorId, "Дубли доставки", "П12.2");
        OffsetDateTime base = seconds(utcNow().minus(10, ChronoUnit.MINUTES));

        // Один и тот же result_id получен трижды; актуальна последняя запись.
        UUID resultId = UUID.randomUUID();
        receiveResult(jdbc, task, resultId, "SUCCESS", base, base.plus(1, ChronoUnit.MINUTES));
        receiveResult(jdbc, task, resultId, "SUCCESS", base, base.plus(2, ChronoUnit.MINUTES));
        var third = receiveResult(jdbc, task, resultId, "SUCCESS", base, base.plus(3, ChronoUnit.MINUTES));
        makeActual(jdbc, task, third.id());

        JsonNode page = performJson(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        assertEquals(1, page.get("totalElements").asLong());
        assertEquals(List.of(task.toString()), reportIds(page));
        assertEquals(base.plus(3, ChronoUnit.MINUTES).toInstant(),
                OffsetDateTime.parse(page.get("content").get(0).get("succeededAt").asText()).toInstant());
    }

    @Test
    void initiatorIsForcedToOwnDataRegardlessOfScopeAndInitiatorParams() throws Exception {
        String initiatorA = "init-a-" + UUID.randomUUID();
        String initiatorB = "init-b-" + UUID.randomUUID();
        UUID initiatorAId = insertUser(jdbc, initiatorA, Role.INITIATOR);
        UUID initiatorBId = insertUser(jdbc, initiatorB, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(10, ChronoUnit.MINUTES));
        UUID taskA = insertTask(jdbc, initiatorAId, "Задание A", "своё");
        UUID taskB = insertTask(jdbc, initiatorBId, "Задание B", "чужое");
        receiveActualSuccess(jdbc, taskA, base, base.plus(1, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, taskB, base, base.plus(1, ChronoUnit.MINUTES));

        var callerA = principal(initiatorAId, initiatorA, Role.INITIATOR);

        // Попытка запросить общий отчёт и чужого инициатора игнорируется сервером.
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("scope", "all");
        params.add("initiator", initiatorB);
        JsonNode page = performJson(mvc, callerA, params);
        assertEquals(List.of(taskA.toString()), reportIds(page));
        assertEquals(1, page.get("totalElements").asLong());

        // Явный scope=mine даёт ту же выборку.
        params = new LinkedMultiValueMap<>();
        params.add("scope", "mine");
        assertEquals(List.of(taskA.toString()), reportIds(performJson(mvc, callerA, params)));

        // Без параметров — тоже только свои задания.
        assertEquals(List.of(taskA.toString()), reportIds(performJson(mvc, callerA, null)));
    }

    @Test
    void operatorAndManagerGetGeneralReportWithInitiatorFilter() throws Exception {
        String initiatorA = "init-a-" + UUID.randomUUID();
        String initiatorB = "init-b-" + UUID.randomUUID();
        UUID initiatorAId = insertUser(jdbc, initiatorA, Role.INITIATOR);
        UUID initiatorBId = insertUser(jdbc, initiatorB, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        UUID managerId = insertUser(jdbc, "manager-" + UUID.randomUUID(), Role.MANAGER);
        OffsetDateTime base = seconds(utcNow().minus(10, ChronoUnit.MINUTES));
        UUID taskA = insertTask(jdbc, initiatorAId, "Задание A", "инициатор A");
        UUID taskB = insertTask(jdbc, initiatorBId, "Задание B", "инициатор B");
        receiveActualSuccess(jdbc, taskA, base, base.plus(1, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, taskB, base, base.plus(2, ChronoUnit.MINUTES));

        // Общий отчёт оператора содержит оба задания.
        JsonNode operatorPage = performJson(mvc, principal(operatorId, "op", Role.OPERATOR), null);
        List<String> operatorIds = reportIds(operatorPage);
        assertTrue(operatorIds.containsAll(List.of(taskA.toString(), taskB.toString())));

        // Фильтр по инициатору сужает общий отчёт.
        MultiValueMap<String, String> filter = new LinkedMultiValueMap<>();
        filter.add("initiator", initiatorB);
        JsonNode filtered = performJson(mvc, principal(operatorId, "op", Role.OPERATOR), filter);
        assertEquals(List.of(taskB.toString()), reportIds(filtered));
        assertEquals(initiatorB, filtered.get("content").get(0).get("initiatorLogin").asText());

        // Руководитель получает те же общие данные и фильтры (чтение).
        JsonNode managerFiltered = performJson(mvc, principal(managerId, "mgr", Role.MANAGER), filter);
        assertEquals(List.of(taskB.toString()), reportIds(managerFiltered));

        // scope=mine от оператора не сужает общий отчёт: своих заданий у роли нет.
        MultiValueMap<String, String> mine = new LinkedMultiValueMap<>();
        mine.add("scope", "mine");
        mine.add("initiator", initiatorA);
        JsonNode operatorMine = performJson(mvc, principal(operatorId, "op", Role.OPERATOR), mine);
        assertEquals(List.of(taskA.toString()), reportIds(operatorMine));
    }

    @Test
    void periodFiltersReceivedAtOfActualResult() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(60, ChronoUnit.MINUTES));
        UUID early = insertTask(jdbc, initiatorId, "Ранний успех", "вне периода");
        UUID inside = insertTask(jdbc, initiatorId, "Успех в периоде", "граница включительно");
        receiveActualSuccess(jdbc, early, base, base.plus(5, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, inside, base, base.plus(30, ChronoUnit.MINUTES));
        var caller = principal(initiatorId, initiator, Role.INITIATOR);

        // Период фильтрует received_at актуального результата, границы включительны.
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("from", base.plus(10, ChronoUnit.MINUTES).toString());
        params.add("to", base.plus(30, ChronoUnit.MINUTES).toString());
        assertEquals(List.of(inside.toString()), reportIds(performJson(mvc, caller, params)));

        params = new LinkedMultiValueMap<>();
        params.add("to", base.plus(5, ChronoUnit.MINUTES).toString());
        assertEquals(List.of(early.toString()), reportIds(performJson(mvc, caller, params)));

        params = new LinkedMultiValueMap<>();
        params.add("from", base.plus(31, ChronoUnit.MINUTES).toString());
        assertEquals(0, performJson(mvc, caller, params).get("totalElements").asLong());

        // Ошибки валидации периода — единый формат без stack trace.
        mvc.perform(get("/api/reports/executions").principal(caller)
                        .param("from", "не-дата"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"))
                .andExpect(jsonPath("$.message").value("Ошибка валидации запроса"));
        mvc.perform(get("/api/reports/executions").principal(caller)
                        .param("from", base.plus(30, ChronoUnit.MINUTES).toString())
                        .param("to", base.plus(10, ChronoUnit.MINUTES).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));
    }

    @Test
    void sortingAndPaginationFollowContract() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(50, ChronoUnit.MINUTES));
        // createdAt: t1 < t2 < t3; succeededAt в обратном порядке.
        UUID t1 = insertTask(jdbc, initiatorId, "Первое", "t1");
        UUID t2 = insertTask(jdbc, initiatorId, "Второе", "t2");
        UUID t3 = insertTask(jdbc, initiatorId, "Третье", "t3");
        setCreatedAt(jdbc, t1, base);
        setCreatedAt(jdbc, t2, base.plus(1, ChronoUnit.MINUTES));
        setCreatedAt(jdbc, t3, base.plus(2, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, t1, base, base.plus(30, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, t2, base, base.plus(20, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, t3, base, base.plus(10, ChronoUnit.MINUTES));
        var caller = principal(initiatorId, initiator, Role.INITIATOR);

        // Сортировка по умолчанию — createdAt,desc.
        JsonNode byDefault = performJson(mvc, caller, null);
        assertEquals(List.of(t3.toString(), t2.toString(), t1.toString()), reportIds(byDefault));

        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("sort", "succeededAt,asc");
        assertEquals(List.of(t3.toString(), t2.toString(), t1.toString()),
                reportIds(performJson(mvc, caller, params)));

        params = new LinkedMultiValueMap<>();
        params.add("sort", "occurredAt,desc");
        assertEquals(3, performJson(mvc, caller, params).get("content").size());

        // Пагинация: точные totalElements/totalPages и срезы страниц.
        params = new LinkedMultiValueMap<>();
        params.add("size", "2");
        params.add("page", "0");
        JsonNode firstPage = performJson(mvc, caller, params);
        assertEquals(List.of(t3.toString(), t2.toString()), reportIds(firstPage));
        assertEquals(3, firstPage.get("totalElements").asLong());
        assertEquals(2, firstPage.get("totalPages").asInt());
        params.set("page", "1");
        JsonNode secondPage = performJson(mvc, caller, params);
        assertEquals(List.of(t1.toString()), reportIds(secondPage));
        assertEquals(1, secondPage.get("page").asInt());
        assertEquals(2, secondPage.get("size").asInt());
    }

    @Test
    void invalidParametersReturnValidationError() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        var caller = principal(initiatorId, initiator, Role.INITIATOR);

        mvc.perform(get("/api/reports/executions").principal(caller).param("scope", "everything"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("scope"));
        mvc.perform(get("/api/reports/executions").principal(caller).param("sort", "title,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
        mvc.perform(get("/api/reports/executions").principal(caller).param("sort", "createdAt,sideways"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("sort"));
        mvc.perform(get("/api/reports/executions").principal(caller).param("page", "-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));
        mvc.perform(get("/api/reports/executions").principal(caller).param("size", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));
        mvc.perform(get("/api/reports/executions").principal(caller).param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));
        mvc.perform(get("/api/reports/executions").principal(caller)
                        .param("initiator", "x".repeat(65)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("initiator"));
    }

    @Test
    void unauthenticatedRequestIsRejected() throws Exception {
        mvc.perform(get("/api/reports/executions"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(get("/api/reports/executions.csv"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void emptySelectionReturnsEmptyPageWithoutInventedRows() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        var caller = principal(initiatorId, initiator, Role.INITIATOR);

        JsonNode page = performJson(mvc, caller, null);
        assertEquals(0, page.get("totalElements").asLong());
        assertEquals(0, page.get("totalPages").asInt());
        assertEquals(0, page.get("content").size());

        // Фильтр по несуществующему инициатору у оператора — тоже честный ноль.
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("initiator", "no-such-" + UUID.randomUUID());
        JsonNode operatorPage = performJson(mvc, principal(operatorId, "op", Role.OPERATOR), params);
        assertEquals(0, operatorPage.get("totalElements").asLong());
        assertEquals(0, operatorPage.get("content").size());
    }
}
