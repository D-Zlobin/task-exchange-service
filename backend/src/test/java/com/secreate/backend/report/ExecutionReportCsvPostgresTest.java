package com.secreate.backend.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/reports/executions.csv против реального PostgreSQL: эквивалентность
 * JSON-отчёту (тот же dataset, фильтры и порядок), выгрузка без пагинации,
 * заголовки Content-Type/Content-Disposition, RFC 4180-экранирование, UTF-8
 * и честный пустой результат.
 */
class ExecutionReportCsvPostgresTest extends ExecutionReportPostgresTestBase {

    private static final String HEADER = "businessTaskId,title,initiatorLogin,occurredAt,succeededAt,"
            + "manualClosePreceded,manualClosedAt,manualCloseReason";

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = reportMvc(reportService(dataSource));
    }

    @Test
    void csvMatchesJsonDatasetFiltersAndOrderWithoutPagination() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        OffsetDateTime base = seconds(utcNow().minus(40, ChronoUnit.MINUTES));
        // Три успеха в периоде и один вне его; порядок createdAt,desc.
        UUID t1 = insertTask(jdbc, initiatorId, "Первое", "p1");
        UUID t2 = insertTask(jdbc, initiatorId, "Второе", "p2");
        UUID t3 = insertTask(jdbc, initiatorId, "Третье", "p3");
        UUID outside = insertTask(jdbc, initiatorId, "Вне периода", "p4");
        setCreatedAt(jdbc, t1, base);
        setCreatedAt(jdbc, t2, base.plus(1, ChronoUnit.MINUTES));
        setCreatedAt(jdbc, t3, base.plus(2, ChronoUnit.MINUTES));
        setCreatedAt(jdbc, outside, base.minus(1, ChronoUnit.DAYS));
        receiveActualSuccess(jdbc, t1, base, base.plus(10, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, t2, base, base.plus(11, ChronoUnit.MINUTES));
        // Поздний успех после ручного закрытия — строка CSV обязана нести данные закрытия.
        insertManualClose(jdbc, t3, operatorId, "Срок вышел", base.plus(2, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, t3, base.plus(3, ChronoUnit.MINUTES), base.plus(12, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, outside, base.minus(1, ChronoUnit.DAYS), base.minus(1, ChronoUnit.DAYS)
                .plus(1, ChronoUnit.MINUTES));

        var caller = principal(initiatorId, initiator, Role.INITIATOR);
        MultiValueMap<String, String> filters = new LinkedMultiValueMap<>();
        filters.add("from", base.plus(5, ChronoUnit.MINUTES).toString());
        filters.add("to", base.plus(20, ChronoUnit.MINUTES).toString());

        JsonNode json = performJson(mvc, caller, filters);
        List<String> jsonIds = reportIds(json);
        assertEquals(List.of(t3.toString(), t2.toString(), t1.toString()), jsonIds);

        String csv = performCsv(mvc, caller, filters);
        List<String> csvLines = lines(csv);
        assertEquals(HEADER, csvLines.get(0));
        assertEquals(jsonIds.size(), csvLines.size() - 1);
        List<String> csvIds = new ArrayList<>();
        for (int i = 1; i < csvLines.size(); i++) {
            csvIds.add(csvLines.get(i).substring(0, csvLines.get(i).indexOf(',')));
        }
        assertEquals(jsonIds, csvIds);

        // CSV без пагинации: параметры page/size не входят в контракт и игнорируются.
        MultiValueMap<String, String> paged = new LinkedMultiValueMap<>();
        paged.add("page", "0");
        paged.add("size", "1");
        String unpagedCsv = performCsv(mvc, caller, paged);
        assertEquals(4, lines(unpagedCsv).size() - 1);

        // Строка позднего успеха содержит признак и данные закрытия.
        String closedRow = lines(unpagedCsv).stream()
                .filter(line -> line.startsWith(t3.toString()))
                .findFirst().orElseThrow();
        assertTrue(closedRow.contains(",true,"));
        assertTrue(closedRow.contains("Срок вышел"));
    }

    @Test
    void csvEscapesSpecialCharactersPerRfc4180() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        OffsetDateTime succeededAt = seconds(utcNow().minus(5, ChronoUnit.MINUTES));
        OffsetDateTime occurredAt = succeededAt.minus(1, ChronoUnit.MINUTES);
        OffsetDateTime closedAt = succeededAt.minus(2, ChronoUnit.MINUTES);
        String title = "Отчёт, \"квартальный\"\nсрочный";
        String reason = "Причина, с \"кавычками\"";
        UUID task = insertTask(jdbc, initiatorId, title, "спецсимволы");
        insertManualClose(jdbc, task, operatorId, reason, closedAt);
        receiveActualSuccess(jdbc, task, occurredAt, succeededAt);

        String csv = performCsv(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        String expected = HEADER + "\r\n"
                + task + ",\"Отчёт, \"\"квартальный\"\"\nсрочный\"," + initiator + ","
                + iso(occurredAt) + "," + iso(succeededAt) + ",true,"
                + iso(closedAt) + ",\"Причина, с \"\"кавычками\"\"\"\r\n";
        assertEquals(expected, csv);
    }

    @Test
    void csvRespondsWithUtf8ContentTypeAndDisposition() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(10, ChronoUnit.MINUTES));
        UUID task = insertTask(jdbc, initiatorId, "Кириллическое название", "utf-8");
        receiveActualSuccess(jdbc, task, base, base.plus(1, ChronoUnit.MINUTES));

        MvcResult result = mvc.perform(get("/api/reports/executions.csv")
                        .principal(principal(initiatorId, initiator, Role.INITIATOR)))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"executions-report.csv\""))
                .andReturn();
        assertEquals("text/csv;charset=UTF-8", result.getResponse().getContentType());
        String body = new String(result.getResponse().getContentAsByteArray(),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(body.contains("Кириллическое название"), "UTF-8 кириллица в теле CSV");
        assertTrue(body.endsWith("\r\n"), "CRLF-завершение строк по RFC 4180");
        assertTrue(Arrays.stream(body.split("\r\n")).findFirst().orElseThrow().equals(HEADER));
    }

    @Test
    void csvOfEmptySelectionContainsOnlyHeader() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);

        String csv = performCsv(mvc, principal(initiatorId, initiator, Role.INITIATOR), null);
        assertEquals(HEADER + "\r\n", csv);
    }

    @Test
    void csvValidatesFiltersLikeJson() throws Exception {
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        var caller = principal(initiatorId, initiator, Role.INITIATOR);

        mvc.perform(get("/api/reports/executions.csv").principal(caller).param("from", "вчера"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("from"));
        mvc.perform(get("/api/reports/executions.csv").principal(caller).param("scope", "everything"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("scope"));
    }

    @Test
    void csvIsForcedToOwnDataForInitiator() throws Exception {
        String initiatorA = "init-a-" + UUID.randomUUID();
        String initiatorB = "init-b-" + UUID.randomUUID();
        UUID initiatorAId = insertUser(jdbc, initiatorA, Role.INITIATOR);
        UUID initiatorBId = insertUser(jdbc, initiatorB, Role.INITIATOR);
        OffsetDateTime base = seconds(utcNow().minus(10, ChronoUnit.MINUTES));
        UUID taskA = insertTask(jdbc, initiatorAId, "Своё задание", "a");
        UUID taskB = insertTask(jdbc, initiatorBId, "Чужое задание", "b");
        receiveActualSuccess(jdbc, taskA, base, base.plus(1, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, taskB, base, base.plus(1, ChronoUnit.MINUTES));

        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("scope", "all");
        params.add("initiator", initiatorB);
        String csv = performCsv(mvc, principal(initiatorAId, initiatorA, Role.INITIATOR), params);
        List<String> csvLines = lines(csv);
        assertEquals(2, csvLines.size());
        assertTrue(csvLines.get(1).startsWith(taskA.toString()));
    }

    private static List<String> lines(String csv) {
        String trimmed = csv.endsWith("\r\n") ? csv.substring(0, csv.length() - 2) : csv;
        return List.of(trimmed.split("\r\n", -1));
    }

    private static String iso(OffsetDateTime value) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value.withOffsetSameInstant(ZoneOffset.UTC));
    }
}
