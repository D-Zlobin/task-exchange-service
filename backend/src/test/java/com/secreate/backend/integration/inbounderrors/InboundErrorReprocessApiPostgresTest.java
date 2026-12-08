package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.integration.results.InboundErrorRecorder;
import com.secreate.backend.integration.results.ReceivedResultRepository;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/operator/inbound-errors/{id}/reprocess против реального
 * PostgreSQL (П09, main-db §6.6): успешная обработка сохранённого сообщения
 * общим обработчиком результатов закрывает ошибку и связывает её с заданием;
 * неуспех добавляет FAILED-попытку без изменения бизнес-состояния и без
 * новых записей реестра; неаутентифицированное сообщение не обрабатывается
 * никогда; Idempotency-Key защищает от двойного клика.
 */
class InboundErrorReprocessApiPostgresTest extends InboundErrorsPostgresTestBase {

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

    private ResultActions reprocess(MockMvc mockMvc, UUID errorId, String key) throws Exception {
        var request = post("/api/operator/inbound-errors/{id}/reprocess", errorId)
                .principal(principal(operatorId, operatorLogin, Role.OPERATOR));
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request);
    }

    private ResultActions reprocess(UUID errorId, String key) throws Exception {
        return reprocess(mvc, errorId, key);
    }

    private long attempts(UUID errorId, String outcome) {
        return countRows(jdbc, "SELECT count(*) FROM inbound_error_attempts a JOIN inbound_errors e"
                + " ON e.id = a.inbound_error_id WHERE e.public_id = ? AND a.outcome = ?", errorId, outcome);
    }

    private long actionKeys(UUID errorId) {
        return countRows(jdbc, "SELECT count(*) FROM action_keys k JOIN inbound_errors e"
                + " ON e.id = k.subject_error_id WHERE e.public_id = ?", errorId);
    }

    @Test
    void successfulReprocessClosesErrorLinksTaskAndStoresResult() throws Exception {
        // Сообщение пришло до создания задания: класс UNKNOWN_BUSINESS_TASK (П09.5).
        UUID taskId = UUID.randomUUID();
        UUID resultId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        String payload = successMessage(resultId, taskId, operationId, 3, utcNow().minusSeconds(300));
        UUID errorId = insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание " + taskId, payload, true,
                taskId, operationId, resultId, utcNow().minusSeconds(240));
        // Причина устранена: задание создано и ждёт результата.
        jdbc.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                        + "VALUES (?, ?, 'Появившееся задание', 'Создано после сообщения', ?)",
                taskId, initiatorId, java.sql.Timestamp.from(utcNow().toInstant()));
        jdbc.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                        + " attempt_count, updated_at) VALUES (?, 'PENDING_RESULT', NULL, 1, ?)",
                taskId, java.sql.Timestamp.from(utcNow().toInstant()));

        reprocess(errorId, "reprocess-key-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.linkedBusinessTaskId").value(taskId.toString()))
                .andExpect(jsonPath("$.reprocessable").value(false))
                .andExpect(jsonPath("$.processingHistory.length()").value(3))
                .andExpect(jsonPath("$.processingHistory[0].action").value("RECEIVED"))
                .andExpect(jsonPath("$.processingHistory[1].action").value("REPROCESS_SUCCEEDED"))
                .andExpect(jsonPath("$.processingHistory[1].actor").value(operatorLogin))
                .andExpect(jsonPath("$.processingHistory[2].action").value("RESOLVED"))
                .andExpect(jsonPath("$.processingHistory[2].actor").value(operatorLogin))
                .andExpect(jsonPath("$.processingHistory[2].reason").exists());

        // Обработка использовала сохранённый payload: получение записано общим обработчиком.
        var receipt = jdbc.queryForMap("SELECT result_id, outcome, source, payload::text AS payload"
                + " FROM received_results WHERE business_task_id = ?", taskId);
        assertThat(receipt.get("result_id")).isEqualTo(resultId);
        assertThat(receipt.get("outcome")).isEqualTo("SUCCESS");
        assertThat(receipt.get("source")).isEqualTo("CALLBACK");
        assertThat((String) receipt.get("payload")).contains("\"sum\"").contains("42");
        // Актуальный указатель и состояние обмена обновлены по правилам приёма.
        assertThat(countRows(jdbc, "SELECT count(*) FROM tasks t JOIN received_results rr"
                + " ON rr.id = t.latest_received_result_id WHERE t.business_task_id = ?"
                + " AND rr.result_id = ?", taskId, resultId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT exchange_state FROM delivery_queue"
                + " WHERE business_task_id = ?", String.class, taskId)).isEqualTo("PROCESSING_COMPLETED");
        assertThat(countRows(jdbc, "SELECT count(*) FROM task_history WHERE business_task_id = ?"
                + " AND event_type = 'RESULT_RECEIVED'", taskId)).isEqualTo(1);

        // Ошибка закрыта автоматически: служебная причина, автор — оператор повтора.
        var row = jdbc.queryForMap("SELECT status, resolve_reason, resolve_reason_norm,"
                + " (resolved_by = ?) AS by_operator, resolved_at IS NOT NULL AS has_time,"
                + " linked_business_task_id FROM inbound_errors WHERE public_id = ?", operatorId, errorId);
        assertThat(row.get("status")).isEqualTo("RESOLVED");
        assertThat((String) row.get("resolve_reason")).contains("автоматически");
        assertThat(row.get("resolve_reason_norm")).isEqualTo(
                InboundErrorRequestHasher.normalizeReason((String) row.get("resolve_reason")));
        assertThat(row.get("by_operator")).isEqualTo(true);
        assertThat(row.get("has_time")).isEqualTo(true);
        assertThat(row.get("linked_business_task_id")).isEqualTo(taskId);

        assertThat(attempts(errorId, "SUCCESS")).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);
        var attempt = jdbc.queryForMap("SELECT a.attempt_no, a.action_key_id IS NOT NULL AS has_key,"
                + " (a.actor_id = ?) AS by_operator FROM inbound_error_attempts a"
                + " JOIN inbound_errors e ON e.id = a.inbound_error_id WHERE e.public_id = ?",
                operatorId, errorId);
        assertThat(attempt.get("attempt_no")).isEqualTo(1);
        assertThat(attempt.get("has_key")).isEqualTo(true);
        assertThat(attempt.get("by_operator")).isEqualTo(true);
    }

    @Test
    void sameKeyReplayDoesNotRepeatProcessing() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Задание повтора", "PENDING_RESULT");
        UUID resultId = UUID.randomUUID();
        String payload = successMessage(resultId, taskId, UUID.randomUUID(), 1, utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки: DataAccessException", payload, true,
                taskId, UUID.randomUUID(), resultId, utcNow().minusSeconds(30));

        reprocess(errorId, "reprocess-key-2").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));
        reprocess(errorId, "reprocess-key-2").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.linkedBusinessTaskId").value(taskId.toString()));

        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId)).isEqualTo(1);
        assertThat(attempts(errorId, "SUCCESS")).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);
    }

    @Test
    void reprocessAfterResolutionIsRejected() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Задание конфликта", "PENDING_RESULT");
        String payload = successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1,
                utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки", payload, true, taskId, null, null, utcNow());

        reprocess(errorId, "reprocess-key-3").andExpect(status().isOk());
        // Намеренный новый ключ по уже разрешённой ошибке — конфликт перехода.
        reprocess(errorId, "reprocess-key-4")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId)).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);
    }

    @Test
    void malformedMessageFailsAgainWithoutTouchingBusinessState() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Задание повреждённого", "PENDING_RESULT");
        UUID errorId = insertInboundError(jdbc, "MALFORMED_PAYLOAD",
                "Отсутствует обязательное поле outcome", "{\"broken\":true}", true,
                null, null, null, utcNow());

        reprocess(errorId, "reprocess-key-5")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.reprocessable").value(true))
                .andExpect(jsonPath("$.processingHistory.length()").value(2))
                .andExpect(jsonPath("$.processingHistory[1].action").value("REPROCESS_ATTEMPTED"))
                .andExpect(jsonPath("$.processingHistory[1].actor").value(operatorLogin))
                .andExpect(jsonPath("$.processingHistory[1].message").value(
                        org.hamcrest.Matchers.containsString("не прошло валидацию")));

        // Бизнес-состояние не изменилось, новых записей реестра нет.
        assertThat(jdbc.queryForObject("SELECT exchange_state FROM delivery_queue"
                + " WHERE business_task_id = ?", String.class, taskId)).isEqualTo("PENDING_RESULT");
        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId)).isZero();
        assertThat(countRows(jdbc, "SELECT count(*) FROM inbound_errors WHERE business_task_id = ?",
                taskId)).isZero();
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);

        // Повтор с тем же ключом — без второй попытки; новый ключ — намеренная новая попытка.
        reprocess(errorId, "reprocess-key-5").andExpect(status().isOk());
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
        reprocess(errorId, "reprocess-key-6").andExpect(status().isOk());
        assertThat(attempts(errorId, "FAILED")).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT MAX(a.attempt_no) FROM inbound_error_attempts a"
                + " JOIN inbound_errors e ON e.id = a.inbound_error_id WHERE e.public_id = ?",
                Integer.class, errorId)).isEqualTo(2);
    }

    @Test
    void stillUnknownTaskFailsWithoutNewRegistryEntries() throws Exception {
        UUID unknownTask = UUID.randomUUID();
        String payload = successMessage(UUID.randomUUID(), unknownTask, UUID.randomUUID(), 1,
                utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "UNKNOWN_BUSINESS_TASK",
                "Сообщение ссылается на неизвестное задание " + unknownTask, payload, true,
                unknownTask, null, null, utcNow());
        long registrySize = countRows(jdbc, "SELECT count(*) FROM inbound_errors");

        reprocess(errorId, "reprocess-key-7")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.processingHistory[1].message").value(
                        org.hamcrest.Matchers.containsString("неизвестно")));

        // Неуспех не плодит новые записи реестра и не меняет бизнес-состояние.
        assertThat(countRows(jdbc, "SELECT count(*) FROM inbound_errors")).isEqualTo(registrySize);
        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                unknownTask)).isZero();
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);
    }

    @Test
    void unauthenticatedMessageCanNeverBeReprocessed() throws Exception {
        UUID errorId = insertInboundError(jdbc, "UNAUTHENTICATED",
                "Сообщение отклонено: неверный или отсутствующий сервисный токен; тело не сохранено",
                "{}", false, null, null, null, utcNow());

        reprocess(errorId, "reprocess-key-8")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        assertThat(attempts(errorId, "FAILED")).isZero();
        assertThat(attempts(errorId, "SUCCESS")).isZero();
        assertThat(actionKeys(errorId)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM inbound_errors WHERE public_id = ?",
                String.class, errorId)).isEqualTo("OPEN");
    }

    @Test
    void temporaryFailureRollsBackStateAndRecordsFailedAttempt() throws Exception {
        UUID taskId = insertTask(jdbc, initiatorId, "Задание временного сбоя", "PENDING_RESULT");
        String payload = successMessage(UUID.randomUUID(), taskId, UUID.randomUUID(), 1,
                utcNow().minusSeconds(60));
        UUID errorId = insertInboundError(jdbc, "TEMPORARILY_UNPROCESSABLE",
                "Временный сбой обработки: DataAccessException", payload, true,
                taskId, null, null, utcNow());

        // Обработчик падает неожиданно: транзакция обработки откатывается целиком.
        ResultProcessingService failingProcessing = new ResultProcessingService(
                new DataSourceTransactionManager(dataSource),
                new ReceivedResultRepository(jdbc),
                new InboundErrorRecorder(jdbc),
                Clock.systemUTC()) {
            @Override
            public Acceptance receive(String rawBody) {
                throw new IllegalStateException("Стендовый временный сбой");
            }
        };
        MockMvc failingMvc = mvc(service(dataSource, failingProcessing));

        reprocess(failingMvc, errorId, "reprocess-key-9")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.processingHistory[1].action").value("REPROCESS_ATTEMPTED"))
                .andExpect(jsonPath("$.processingHistory[1].message").value(
                        org.hamcrest.Matchers.containsString("Временный сбой обработки")));

        assertThat(jdbc.queryForObject("SELECT exchange_state FROM delivery_queue"
                + " WHERE business_task_id = ?", String.class, taskId)).isEqualTo("PENDING_RESULT");
        assertThat(countRows(jdbc, "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                taskId)).isZero();
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
        assertThat(actionKeys(errorId)).isEqualTo(1);

        // Повтор того же ключа — replay без второй попытки даже после сбоя.
        reprocess(failingMvc, errorId, "reprocess-key-9").andExpect(status().isOk());
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
    }

    @Test
    void missingKeyAndUnknownIdsAreRejected() throws Exception {
        UUID errorId = insertInboundError(jdbc, "MALFORMED_PAYLOAD", "Повреждено", "{}", true,
                null, null, null, utcNow());

        reprocess(errorId, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
        reprocess(errorId, "k".repeat(256)).andExpect(status().isBadRequest());
        reprocess(UUID.randomUUID(), "reprocess-key-10").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/operator/inbound-errors/not-a-uuid/reprocess")
                        .header("Idempotency-Key", "reprocess-key-10")
                        .principal(principal(operatorId, operatorLogin, Role.OPERATOR)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("id"));

        assertThat(actionKeys(errorId)).isZero();
        assertThat(attempts(errorId, "FAILED")).isZero();
    }

    @Test
    void anonymousRequestIsUnauthorized() throws Exception {
        UUID errorId = insertInboundError(jdbc, "MALFORMED_PAYLOAD", "Повреждено", "{}", true,
                null, null, null, utcNow());
        mvc.perform(post("/api/operator/inbound-errors/{id}/reprocess", errorId)
                        .header("Idempotency-Key", "reprocess-key-11"))
                .andExpect(status().isUnauthorized());
        assertThat(actionKeys(errorId)).isZero();
    }

    @Test
    void openErrorWithoutTaskIdShowsNullLinkAfterFailedAttempt() throws Exception {
        UUID errorId = insertInboundError(jdbc, "MALFORMED_PAYLOAD",
                "Тело запроса не является корректным JSON-объектом",
                "{\"unparseable\":true,\"rawPreview\":\"oops\"}", true,
                null, null, null, utcNow());

        reprocess(errorId, "reprocess-key-12")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.businessTaskId").value(nullValue()))
                .andExpect(jsonPath("$.linkedBusinessTaskId").value(nullValue()));
        assertThat(attempts(errorId, "FAILED")).isEqualTo(1);
    }
}
