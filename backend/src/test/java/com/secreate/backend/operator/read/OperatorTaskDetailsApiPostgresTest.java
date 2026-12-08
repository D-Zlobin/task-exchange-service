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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /api/operator/tasks/{id} против реального PostgreSQL: техническая
 * карточка с бизнес-полями только для чтения, состояниями обмена и
 * фактического исполнения, следующей попыткой, числом отправок, диагностикой
 * последней ошибки и ручным закрытием; 404 без утечки деталей. Прямой вызов
 * OperatorTaskReadService.details(UUID) — согласованный контракт с WP-03-10.
 */
class OperatorTaskDetailsApiPostgresTest extends OperatorReadPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private MockMvc mvc;
    private OperatorTaskReadService service;
    private String operatorLogin;
    private UUID operatorId;
    private String initiatorLogin;
    private UUID initiatorId;

    @BeforeEach
    void setUp() {
        service = readService(dataSource);
        mvc = readMvc(service);
        operatorLogin = "operator-" + UUID.randomUUID();
        operatorId = insertUser(jdbc, operatorLogin, Role.OPERATOR);
        initiatorLogin = "init-" + UUID.randomUUID();
        initiatorId = insertUser(jdbc, initiatorLogin, Role.INITIATOR);
    }

    @Test
    void detailsReturnsFullTechnicalCard() throws Exception {
        OffsetDateTime created = utcNow().minus(30, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        OffsetDateTime accepted = created.plus(1, ChronoUnit.MINUTES);
        OffsetDateTime nextAttempt = utcNow().plus(3, ChronoUnit.MINUTES);
        UUID origin = insertTask(jdbc, initiatorId, "Исходное задание", "исходное описание");
        UUID copy = insertCorrectedCopy(jdbc, initiatorId, "Исправленная копия", origin);
        setCreatedAt(jdbc, copy, created);
        confirmAcceptance(jdbc, copy, accepted);
        updateQueue(jdbc, copy, "PENDING_RETRY", "TEMPORARY", 4, nextAttempt);
        UUID correlationId = UUID.randomUUID();
        insertDeliveryOperation(jdbc, copy, 4, "SCHEDULER", null, utcNow(), "{\"title\":\"Исправленная копия\"}",
                "NO_RESPONSE", null, "TIMEOUT", "Таймаут ответа внешнего сервиса", 5000L, correlationId);

        mvc.perform(get("/api/operator/tasks/" + copy)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(copy.toString()))
                .andExpect(jsonPath("$.title").value("Исправленная копия"))
                .andExpect(jsonPath("$.description").value("Исправленная копия"))
                .andExpect(jsonPath("$.initiatorLogin").value(initiatorLogin))
                .andExpect(jsonPath("$.correctedFromTaskId").value(origin.toString()))
                .andExpect(jsonPath("$.exchangeState").value("PENDING_RETRY"))
                .andExpect(jsonPath("$.actualOutcome").value("NOT_CONFIRMED"))
                .andExpect(jsonPath("$.lastErrorClass").value("TEMPORARY"))
                .andExpect(jsonPath("$.lastErrorMessage").value("Таймаут ответа внешнего сервиса"))
                .andExpect(jsonPath("$.attemptCount").value(4))
                .andExpect(jsonPath("$.acceptConfirmed").value(true))
                .andExpect(jsonPath("$.manuallyClosed").value(nullValue()));

        String body = mvc.perform(get("/api/operator/tasks/" + copy)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("\"nextAttemptAt\":\"" + nextAttempt.toString().substring(0, 19));
        assertThat(body).contains("\"acceptConfirmedAt\":\"" + accepted.toString().substring(0, 19));
    }

    @Test
    void detailsWithoutErrorOmitsErrorClassAndMessage() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Обычное задание", "без ошибок обмена");
        insertDeliveryOperation(jdbc, task, 1, "SCHEDULER", null, utcNow(), "{}",
                "ACCEPTED", "{\"accepted\":true}", null, null, 120L, UUID.randomUUID());

        mvc.perform(get("/api/operator/tasks/" + task)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("PENDING_SEND"))
                .andExpect(jsonPath("$.lastErrorClass").doesNotExist())
                .andExpect(jsonPath("$.lastErrorMessage").value(nullValue()))
                .andExpect(jsonPath("$.acceptConfirmed").value(false))
                .andExpect(jsonPath("$.acceptConfirmedAt").value(nullValue()))
                .andExpect(jsonPath("$.nextAttemptAt").value(nullValue()));
    }

    @Test
    void manualCloseStaysVisibleWithLateSuccessfulResult() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Закрытое задание", "поздний результат после закрытия");
        OffsetDateTime closedAt = utcNow().minus(5, ChronoUnit.MINUTES);
        insertManualClose(jdbc, task, operatorId, "Демонстрация ручного закрытия", closedAt);
        updateQueue(jdbc, task, "MANUALLY_CLOSED", null, 6, null);
        // Поздний успешный результат после закрытия меняет фактическое
        // исполнение, но не отменяет ручное решение.
        var stored = receiveResult(jdbc, task, UUID.randomUUID(), null, "EXECUTION", "SUCCESS",
                "{\"sum\":42}", null, utcNow().minus(10, ChronoUnit.MINUTES), utcNow(), "CALLBACK", null);
        makeActual(jdbc, task, stored.id());

        mvc.perform(get("/api/operator/tasks/" + task)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exchangeState").value("MANUALLY_CLOSED"))
                .andExpect(jsonPath("$.actualOutcome").value("SUCCESS"))
                .andExpect(jsonPath("$.manuallyClosed.closedBy").value(operatorLogin))
                .andExpect(jsonPath("$.manuallyClosed.reason").value("Демонстрация ручного закрытия"))
                .andExpect(jsonPath("$.manuallyClosed.closedAt").isString());
    }

    @Test
    void actualOutcomeFollowsLatestReceivedResult() throws Exception {
        UUID task = insertTask(jdbc, initiatorId, "Смена исхода", "последнее полученное сообщение решает");
        var success = receiveResult(jdbc, task, UUID.randomUUID(), null, "EXECUTION", "SUCCESS",
                "{\"ok\":true}", null, utcNow().minus(2, ChronoUnit.MINUTES), utcNow().minus(2, ChronoUnit.MINUTES),
                "CALLBACK", null);
        makeActual(jdbc, task, success.id());
        var failure = receiveResult(jdbc, task, UUID.randomUUID(), null, "EXECUTION", "FAILURE",
                null, "Внешняя ошибка исполнения", utcNow().minus(5, ChronoUnit.MINUTES), utcNow(), "CALLBACK", null);
        makeActual(jdbc, task, failure.id());

        mvc.perform(get("/api/operator/tasks/" + task)
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actualOutcome").value("FAILURE"));
    }

    @Test
    void unknownTaskGives404WithoutInternals() throws Exception {
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID())
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Задание не найдено"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void malformedTaskIdGives400() throws Exception {
        mvc.perform(get("/api/operator/tasks/not-a-uuid")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));
    }

    @Test
    void missingPrincipalGives401() throws Exception {
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    /** Согласованная точка чтения для WP-03-10: details(UUID) и 404-исключение. */
    @Test
    void serviceDetailsContractForRetryCloseResponses() {
        UUID task = insertTask(jdbc, initiatorId, "Контрактная карточка", "для WP-03-10");
        updateQueue(jdbc, task, "PENDING_SEND", null, 2, utcNow().plus(1, ChronoUnit.MINUTES));

        OperatorTaskDetails details = service.details(task);
        assertThat(details.businessTaskId()).isEqualTo(task);
        assertThat(details.title()).isEqualTo("Контрактная карточка");
        assertThat(details.initiatorLogin()).isEqualTo(initiatorLogin);
        assertThat(details.exchangeState().name()).isEqualTo("PENDING_SEND");
        assertThat(details.actualOutcome()).isEqualTo(ActualOutcome.NOT_CONFIRMED);
        assertThat(details.attemptCount()).isEqualTo(2);
        assertThat(details.acceptConfirmed()).isFalse();
        assertThat(details.manuallyClosed()).isNull();

        assertThatThrownBy(() -> service.details(UUID.randomUUID()))
                .isInstanceOf(OperatorTaskNotFoundException.class)
                .hasMessage("Задание не найдено");
    }
}
