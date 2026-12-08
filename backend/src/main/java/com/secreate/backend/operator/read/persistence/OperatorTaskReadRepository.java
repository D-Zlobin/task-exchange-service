package com.secreate.backend.operator.read.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Чтение технического реестра, карточки, операций и результатов оператора из
 * основной БД: tasks, users, delivery_queue, delivery_operations,
 * received_results (в том числе через указатель актуального результата),
 * manual_closures. Только SELECT; состояние не изменяется. Фактическое
 * исполнение всегда выводится из указателя tasks.latest_received_result_id
 * (main-db §3.3, §7), поэтому поздние сообщения и дубли отражаются в
 * хронологии без потери порядка получения.
 */
public class OperatorTaskReadRepository {

    static final String ACTUAL_OUTCOME_CASE = "CASE"
            + " WHEN lr.id IS NULL THEN 'NOT_CONFIRMED'"
            + " WHEN lr.outcome = 'SUCCESS' THEN 'SUCCESS'"
            + " ELSE 'FAILURE' END";

    private static final String REGISTRY_FROM = "FROM tasks t"
            + " JOIN users u ON u.id = t.initiator_id"
            + " LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id"
            + " LEFT JOIN received_results lr ON lr.id = t.latest_received_result_id"
            + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id";

    private final JdbcTemplate jdbc;

    public OperatorTaskReadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Страница общего технического реестра и очереди проблем. Сортировка
     * приходит уже разрешённой через whitelist сервиса (выражение колонки и
     * направление), параметры фильтров — только bind-переменные.
     */
    public ListPage<RegistryRow> list(RegistryCriteria criteria, String orderColumn, boolean nullsLast,
                                      boolean ascending) {
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (criteria.query() != null) {
            where.append(" WHERE (lower(t.title) LIKE '%' || lower(?) || '%' ESCAPE '\\'"
                    + " OR lower(t.description) LIKE '%' || lower(?) || '%' ESCAPE '\\')");
            String escaped = escapeLike(criteria.query());
            args.add(escaped);
            args.add(escaped);
        }
        appendFilter(where, args, "q.exchange_state = ?", criteria.exchangeState());
        appendFilter(where, args, ACTUAL_OUTCOME_CASE + " = ?", criteria.actualOutcome());
        appendFilter(where, args, "q.last_error_class = ?", criteria.errorClass());
        appendFilter(where, args, "u.login = ?", criteria.initiatorLogin());
        if (criteria.from() != null) {
            appendFilter(where, args, "t.created_at >= ?", Timestamp.from(criteria.from().toInstant()));
        }
        if (criteria.to() != null) {
            appendFilter(where, args, "t.created_at <= ?", Timestamp.from(criteria.to().toInstant()));
        }

        Long total = jdbc.queryForObject("SELECT count(*) " + REGISTRY_FROM + where, Long.class, args.toArray());

        String direction = ascending ? "ASC" : "DESC";
        StringBuilder sql = new StringBuilder("SELECT t.business_task_id, t.title, t.created_at,"
                + " u.login AS initiator_login, q.exchange_state, q.last_error_class, q.attempt_count,"
                + " q.next_attempt_at, " + ACTUAL_OUTCOME_CASE + " AS actual_outcome,"
                + " (mc.business_task_id IS NOT NULL) AS manually_closed"
                + " " + REGISTRY_FROM + where
                + " ORDER BY " + orderColumn + " " + direction + (nullsLast ? " NULLS LAST" : "")
                + ", t.business_task_id " + direction + " LIMIT ? OFFSET ?");
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add((long) criteria.size());
        pageArgs.add((long) criteria.page() * criteria.size());
        List<RegistryRow> content = jdbc.query(sql.toString(), (rs, rowNum) -> new RegistryRow(
                rs.getObject("business_task_id", UUID.class),
                rs.getString("title"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("initiator_login"),
                rs.getString("exchange_state"),
                rs.getString("last_error_class"),
                rs.getInt("attempt_count"),
                rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getString("actual_outcome"),
                rs.getBoolean("manually_closed")), pageArgs.toArray());
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /**
     * Факты технической карточки: бизнес-поля, приём, состояние очереди,
     * актуальный результат, ручное закрытие и диагностика последней ошибки
     * обмена из журнала операций. Optional.empty() — задания нет (404).
     */
    public Optional<TaskCardRow> findTaskCard(UUID businessTaskId) {
        String sql = "SELECT t.business_task_id, t.title, t.description, t.created_at,"
                + " t.origin_business_task_id, t.accepted_at, u.login AS initiator_login,"
                + " q.exchange_state, q.last_error_class, q.attempt_count, q.next_attempt_at,"
                + " lr.outcome AS result_outcome,"
                + " mc.reason AS close_reason, mc.closed_at AS close_closed_at, cu.login AS close_by_login,"
                + " (SELECT o.error_detail FROM delivery_operations o"
                + "  WHERE o.business_task_id = t.business_task_id AND o.error_class IS NOT NULL"
                + "  ORDER BY o.attempt_no DESC LIMIT 1) AS last_error_message"
                + " FROM tasks t"
                + " JOIN users u ON u.id = t.initiator_id"
                + " LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id"
                + " LEFT JOIN received_results lr ON lr.id = t.latest_received_result_id"
                + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id"
                + " LEFT JOIN users cu ON cu.id = mc.closed_by"
                + " WHERE t.business_task_id = ?";
        return jdbc.query(sql, rs -> {
            if (!rs.next()) {
                return Optional.<TaskCardRow>empty();
            }
            return Optional.of(new TaskCardRow(
                    rs.getObject("business_task_id", UUID.class),
                    rs.getString("title"),
                    rs.getString("description"),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("origin_business_task_id", UUID.class),
                    rs.getObject("accepted_at", OffsetDateTime.class),
                    rs.getString("initiator_login"),
                    rs.getString("exchange_state"),
                    rs.getString("last_error_class"),
                    rs.getInt("attempt_count"),
                    rs.getObject("next_attempt_at", OffsetDateTime.class),
                    rs.getString("result_outcome"),
                    rs.getString("close_reason"),
                    rs.getObject("close_closed_at", OffsetDateTime.class),
                    rs.getString("close_by_login"),
                    rs.getString("last_error_message")));
        }, businessTaskId);
    }

    /** Страница журнала операций задания; порядок разрешён whitelist сервиса. */
    public ListPage<OperationRow> operations(UUID businessTaskId, String orderColumn, boolean ascending,
                                             int page, int size) {
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM delivery_operations WHERE business_task_id = ?",
                Long.class, businessTaskId);
        String direction = ascending ? "ASC" : "DESC";
        String sql = "SELECT operation_id, business_task_id, attempt_no, sent_at, duration_ms,"
                + " error_class, error_detail, response_payload::text AS response_json,"
                + " request_payload::text AS request_json, correlation_id"
                + " FROM delivery_operations WHERE business_task_id = ?"
                + " ORDER BY " + orderColumn + " " + direction + ", attempt_no " + direction
                + " LIMIT ? OFFSET ?";
        List<OperationRow> content = jdbc.query(sql, (rs, rowNum) -> new OperationRow(
                rs.getObject("operation_id", UUID.class),
                rs.getObject("business_task_id", UUID.class),
                rs.getObject("sent_at", OffsetDateTime.class),
                rs.getObject("duration_ms") == null ? null : rs.getLong("duration_ms"),
                rs.getString("error_class"),
                rs.getString("error_detail"),
                rs.getString("request_json"),
                rs.getString("response_json"),
                rs.getObject("correlation_id", UUID.class)), businessTaskId, (long) size,
                (long) page * size);
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /**
     * Страница хронологии входящих результатов строго в монотонном порядке
     * получения (receive_sequence ASC), включая дубли result_id и сообщения
     * с более ранним occurred_at.
     */
    public ListPage<ResultRow> results(UUID businessTaskId, int page, int size) {
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM received_results WHERE business_task_id = ?",
                Long.class, businessTaskId);
        String sql = "SELECT result_id, business_task_id, operation_id, outcome,"
                + " payload::text AS payload_json, occurred_at, received_at, receive_sequence, source"
                + " FROM received_results WHERE business_task_id = ?"
                + " ORDER BY receive_sequence ASC LIMIT ? OFFSET ?";
        List<ResultRow> content = jdbc.query(sql, (rs, rowNum) -> new ResultRow(
                rs.getObject("result_id", UUID.class),
                rs.getObject("business_task_id", UUID.class),
                rs.getObject("operation_id", UUID.class),
                rs.getString("outcome"),
                rs.getString("payload_json"),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getObject("received_at", OffsetDateTime.class),
                rs.getLong("receive_sequence"),
                rs.getString("source")), businessTaskId, (long) size, (long) page * size);
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /** Существование задания для 404 в журналах операций и результатов. */
    public boolean taskExists(UUID businessTaskId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement("SELECT 1 FROM tasks WHERE business_task_id = ?");
                    ps.setObject(1, businessTaskId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    private static void appendFilter(StringBuilder where, List<Object> args, String condition, Object value) {
        if (value == null) {
            return;
        }
        where.append(where.isEmpty() ? " WHERE " : " AND ").append(condition);
        args.add(value);
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** Критерии реестра оператора; значения enum-фильтров уже проверены сервисом. */
    public record RegistryCriteria(
            String query,
            String exchangeState,
            String actualOutcome,
            String errorClass,
            String initiatorLogin,
            OffsetDateTime from,
            OffsetDateTime to,
            int page,
            int size) {
    }

    public record RegistryRow(UUID businessTaskId, String title, OffsetDateTime createdAt,
                              String initiatorLogin, String exchangeState, String lastErrorClass,
                              int attemptCount, OffsetDateTime nextAttemptAt, String actualOutcome,
                              boolean manuallyClosed) {
    }

    public record TaskCardRow(UUID businessTaskId, String title, String description, OffsetDateTime createdAt,
                              UUID originBusinessTaskId, OffsetDateTime acceptedAt, String initiatorLogin,
                              String exchangeState, String lastErrorClass, int attemptCount,
                              OffsetDateTime nextAttemptAt, String resultOutcome, String closeReason,
                              OffsetDateTime closeClosedAt, String closeByLogin, String lastErrorMessage) {
    }

    public record OperationRow(UUID operationId, UUID businessTaskId, OffsetDateTime sentAt, Long durationMs,
                               String errorClass, String errorDetail, String requestJson, String responseJson,
                               UUID correlationId) {
    }

    public record ResultRow(UUID resultId, UUID businessTaskId, UUID operationId, String outcome,
                            String payloadJson, OffsetDateTime occurredAt, OffsetDateTime receivedAt,
                            long receiveSequence, String source) {
    }

    public record ListPage<T>(List<T> content, long totalElements) {
    }
}
