package com.secreate.backend.integration.results;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Доступ к данным приёма входящих результатов: журнал received_results,
 * условный указатель актуальности tasks.latest_received_result_id, переход
 * состояния обмена и событие истории. Все методы вызываются внутри одной
 * транзакции обработки сообщения; строка задания заблокирована SELECT ... FOR
 * UPDATE до коммита, поэтому параллельные callback/сверка не перезаписывают
 * указатель более позднего получения (main-db §6.4, §7).
 *
 * Канал получения (решение координатора 3C): callback — source = CALLBACK без
 * запуска; сверка — source = RECONCILIATION с reconciliation_run_id. Каждое
 * фактическое сообщение сохраняется отдельной записью в обоих каналах, включая
 * дубли и пересечения каналов (main-db §6.5). Проверки существования записей
 * обслуживают статистику сверки и распознавание MISSING_INBOUND_RESULT.
 */
public class ReceivedResultRepository {

    /** Сохранённая запись получения со значениями, назначенными БД. */
    public record InsertedResult(long id, long receiveSequence) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public ReceivedResultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Блокировка строки задания: сериализует обработку результатов одного
     * задания и ручные действия поверх его состояния. false — задания нет.
     */
    public boolean lockTask(UUID businessTaskId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement(
                            "SELECT 1 FROM tasks WHERE business_task_id = ? FOR UPDATE");
                    ps.setObject(1, businessTaskId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    /** Callback-получение: source = CALLBACK, без запуска сверки. */
    public InsertedResult insertReceivedResult(ResultMessage message, OffsetDateTime receivedAt) {
        return insertReceivedResult(message, receivedAt, null);
    }

    /**
     * Каждое фактическое получение — отдельная запись; receive_sequence назначает БД.
     * reconciliationRunId = null — канал callback (source = CALLBACK), иначе канал
     * сверки (source = RECONCILIATION, ссылка на запуск); ограничения V2 это фиксируют.
     */
    public InsertedResult insertReceivedResult(ResultMessage message, OffsetDateTime receivedAt,
                                               UUID reconciliationRunId) {
        String source = reconciliationRunId == null ? "CALLBACK" : "RECONCILIATION";
        return jdbc.query(con -> {
            var ps = con.prepareStatement(
                    "INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin,"
                            + " external_seq, outcome, payload, error_message, occurred_at, received_at, source,"
                            + " correlation_id, reconciliation_run_id)"
                            + " VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?)"
                            + " RETURNING id, receive_sequence");
            ps.setObject(1, message.resultId());
            ps.setObject(2, message.businessTaskId());
            ps.setObject(3, message.operationId());
            ps.setString(4, message.source());
            ps.setLong(5, message.sequence());
            ps.setString(6, message.outcome());
            ps.setString(7, message.payloadJson());
            ps.setString(8, message.errorMessage());
            ps.setObject(9, Timestamp.from(message.occurredAt().toInstant()));
            ps.setObject(10, Timestamp.from(receivedAt.toInstant()));
            ps.setString(11, source);
            ps.setObject(12, message.correlationId());
            ps.setObject(13, reconciliationRunId);
            return ps;
        }, rs -> {
            rs.next();
            return new InsertedResult(rs.getLong(1), rs.getLong(2));
        });
    }

    /**
     * Результат уже записывался основным приложением (по result_id в рамках
     * задания): false означает пропущенный ранее результат внешнего журнала —
     * расхождение MISSING_INBOUND_RESULT (main-db §3.14, §6.5).
     */
    public boolean existsReceipt(UUID businessTaskId, UUID resultId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement(
                            "SELECT 1 FROM received_results WHERE business_task_id = ? AND result_id = ? LIMIT 1");
                    ps.setObject(1, businessTaskId);
                    ps.setObject(2, resultId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    /**
     * Совпадение с уже принятой записью по (business_task_id, result_id,
     * occurred_at, outcome) — только статистика duplicate_count сверки,
     * вставку получения не отменяет (main-db §3.12, §6.5).
     */
    public boolean existsIdenticalReceipt(UUID businessTaskId, UUID resultId,
                                          OffsetDateTime occurredAt, String outcome) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement(
                            "SELECT 1 FROM received_results WHERE business_task_id = ? AND result_id = ?"
                                    + " AND occurred_at = ? AND outcome = ? LIMIT 1");
                    ps.setObject(1, businessTaskId);
                    ps.setObject(2, resultId);
                    ps.setObject(3, Timestamp.from(occurredAt.toInstant()));
                    ps.setString(4, outcome);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    /**
     * Указатель актуальности обновляется только если новая запись получена
     * позже текущей по receive_sequence (main-db §7); сравнение под блокировкой
     * строки задания исключает потерянные обновления при гонках каналов.
     */
    public boolean makeActualIfNewer(UUID businessTaskId, long receivedResultId, long receiveSequence) {
        int updated = jdbc.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?"
                        + " AND (latest_received_result_id IS NULL"
                        + " OR (SELECT rr.receive_sequence FROM received_results rr"
                        + "      WHERE rr.id = tasks.latest_received_result_id) < ?)",
                receivedResultId, businessTaskId, receiveSequence);
        return updated == 1;
    }

    /**
     * Актуальный результат завершает автоматические отправки. MANUALLY_CLOSED
     * не трогаем: поздний результат меняет фактическое исполнение, но не
     * отменяет ручное закрытие; ACTION_REQUIRED (постоянная ошибка содержимого)
     * сохраняет требование исправленной копии (domain §2, main-db §3.4).
     */
    public void completeExchangeProcessing(UUID businessTaskId, OffsetDateTime now) {
        jdbc.update("UPDATE delivery_queue SET exchange_state = 'PROCESSING_COMPLETED', next_attempt_at = NULL,"
                        + " updated_at = ? WHERE business_task_id = ?"
                        + " AND exchange_state IN ('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT')",
                Timestamp.from(now.toInstant()), businessTaskId);
    }

    /** Значимое событие истории на каждое сохранённое получение, включая дубли. */
    public void insertResultReceivedHistory(UUID businessTaskId, OffsetDateTime eventAt,
                                            long receivedResultId, ResultMessage message,
                                            long receiveSequence, boolean actual) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("resultId", message.resultId().toString());
        detail.put("outcome", message.outcome());
        detail.put("source", "CALLBACK");
        detail.put("receiveSequence", receiveSequence);
        detail.put("actual", actual);
        detail.put("occurredAt", message.occurredAt().toString());
        insertHistory(businessTaskId, "RESULT_RECEIVED", eventAt, receivedResultId, null, detail);
    }

    /**
     * Событие истории для получения каналом сверки (main-db §3.15, §6.5):
     * RESULT_RECOVERED — восстановленный пропущенный результат (его разрешение
     * фиксируется в истории), RESULT_RECEIVED — дубль или пересечение каналов.
     * Событие ссылается на запуск сверки (run_id).
     */
    public void insertReconciledResultHistory(UUID businessTaskId, OffsetDateTime eventAt,
                                              long receivedResultId, ResultMessage message,
                                              long receiveSequence, boolean actual,
                                              UUID reconciliationRunId, boolean recovered) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("resultId", message.resultId().toString());
        detail.put("outcome", message.outcome());
        detail.put("source", "RECONCILIATION");
        detail.put("receiveSequence", receiveSequence);
        detail.put("actual", actual);
        detail.put("occurredAt", message.occurredAt().toString());
        detail.put("runId", reconciliationRunId.toString());
        insertHistory(businessTaskId, recovered ? "RESULT_RECOVERED" : "RESULT_RECEIVED",
                eventAt, receivedResultId, reconciliationRunId, detail);
    }

    /**
     * Расхождение MISSING_INBOUND_RESULT: результат внешнего журнала отсутствовал
     * во входящих до этого запуска (main-db §3.14). Запись открыта (OPEN):
     * автоматического перехода в RESOLVED у сверки нет — разрешение выполняет
     * оператор; факт восстановления представлен событием RESULT_RECOVERED и
     * текстом detail.
     */
    public void insertMissingInboundFinding(UUID reconciliationRunId, ResultMessage message, String detail) {
        jdbc.update("INSERT INTO reconciliation_findings (run_id, type, business_task_id, result_id,"
                        + " external_seq, detail, status) VALUES (?, 'MISSING_INBOUND_RESULT', ?, ?, ?, ?, 'OPEN')",
                reconciliationRunId, message.businessTaskId(), message.resultId(),
                message.sequence(), detail);
    }

    private void insertHistory(UUID businessTaskId, String eventType, OffsetDateTime eventAt,
                               long receivedResultId, UUID runId, Map<String, Object> detail) {
        try {
            jdbc.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind,"
                            + " actor_id, received_result_id, run_id, detail) VALUES (?, ?, ?,"
                            + " 'SYSTEM', NULL, ?, ?, CAST(? AS jsonb))",
                    businessTaskId, eventType, Timestamp.from(eventAt.toInstant()),
                    receivedResultId, runId, json.writeValueAsString(detail));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Невозможно сериализовать деталь события истории", e);
        }
    }
}
