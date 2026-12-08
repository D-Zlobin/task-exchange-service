package com.secreate.backend.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.backend.security.Role;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ActualSuccessQuery.countActualSuccess() для dashboard WP-04-03: тот же
 * критерий актуального успеха, что у отчёта, — счётчик равен totalElements
 * общего отчёта без фильтров и меняется вслед за сменой указателя
 * tasks.latest_received_result_id. Контейнер разделяемый, поэтому проверки
 * строятся на дельтах и равенстве с общим отчётом, а не на абсолютных числах.
 */
class ActualSuccessQueryPostgresTest extends ExecutionReportPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    @Test
    void countFollowsActualSuccessCriterionAndMatchesGeneralReport() throws Exception {
        ExecutionReportService service = reportService(dataSource);
        String initiator = "init-" + UUID.randomUUID();
        UUID initiatorId = insertUser(jdbc, initiator, Role.INITIATOR);
        UUID operatorId = insertUser(jdbc, "oper-" + UUID.randomUUID(), Role.OPERATOR);
        var operator = principal(operatorId, "op", Role.OPERATOR);
        OffsetDateTime base = seconds(utcNow().minus(20, ChronoUnit.MINUTES));

        long before = service.countActualSuccess();
        assertEquals(before, totalElementsOfGeneralReport(service, operator));

        // Приём и ручное закрытие без фактического успеха счётчик не меняют.
        UUID acceptedOnly = insertTask(jdbc, initiatorId, "Только приём", "без результата");
        confirmAcceptance(jdbc, acceptedOnly, utcNow());
        UUID closedOnly = insertTask(jdbc, initiatorId, "Закрыто без факта", "без результата");
        insertManualClose(jdbc, closedOnly, operatorId, "Не дождались", base);
        assertEquals(before, service.countActualSuccess());

        // Актуальный успех увеличивает счётчик ровно на одно задание, дубли — нет.
        UUID succeeded = insertTask(jdbc, initiatorId, "Успех", "с дублями доставки");
        UUID resultId = UUID.randomUUID();
        receiveResult(jdbc, succeeded, resultId, "SUCCESS", base, base.plus(1, ChronoUnit.MINUTES));
        var duplicate = receiveResult(jdbc, succeeded, resultId, "SUCCESS", base,
                base.plus(2, ChronoUnit.MINUTES));
        makeActual(jdbc, succeeded, duplicate.id());
        assertEquals(before + 1, service.countActualSuccess());

        // Актуальная ошибка исполнения после успеха исключает задание из счётчика.
        var failure = receiveResult(jdbc, succeeded, UUID.randomUUID(), "FAILURE",
                base.plus(3, ChronoUnit.MINUTES), base.plus(4, ChronoUnit.MINUTES));
        makeActual(jdbc, succeeded, failure.id());
        assertEquals(before, service.countActualSuccess());

        // Поздний успех после ручного закрытия снова включается в счётчик.
        insertManualClose(jdbc, succeeded, operatorId, "Закрыто до позднего успеха",
                base.plus(5, ChronoUnit.MINUTES));
        receiveActualSuccess(jdbc, succeeded, base.plus(6, ChronoUnit.MINUTES),
                base.plus(7, ChronoUnit.MINUTES));
        assertEquals(before + 1, service.countActualSuccess());

        // Счётчик dashboard всегда равен общему отчёту без фильтров.
        assertEquals(service.countActualSuccess(), totalElementsOfGeneralReport(service, operator));
    }

    private long totalElementsOfGeneralReport(ExecutionReportService service,
                                              com.secreate.backend.security.AuthenticatedUser operator)
            throws Exception {
        var mvc = reportMvc(service);
        JsonNode page = performJson(mvc, operator, null);
        return page.get("totalElements").asLong();
    }
}
