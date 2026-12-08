package com.secreate.backend.task.query.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Чтение реестра, карточки и истории заданий из основной БД: tasks,
 * delivery_queue, received_results (через указатель актуального результата),
 * manual_closures, users, task_history. Только SELECT; состояние не меняется.
 *
 * Пользовательский статус вычисляется одним SQL-выражением USER_STATUS_CASE
 * (единый источник для списка и карточки) по правилам раздельных состояний:
 * подтверждённый приём даёт DONE и не откатывается; постоянная ошибка
 * содержимого до приёма даёт ACTION_REQUIRED; актуальный успешный результат
 * без приёма также даёт DONE; ручное закрытие без приёма — CLOSED_BY_OPERATOR;
 * иначе — SENDING.
 */
public class TaskQueryRepository {

    static final String USER_STATUS_CASE = "CASE"
            + " WHEN t.accepted_at IS NOT NULL THEN 'DONE'"
            + " WHEN q.exchange_state = 'ACTION_REQUIRED' AND q.last_error_class = 'PERMANENT_CONTENT'"
            + " THEN 'ACTION_REQUIRED'"
            + " WHEN lr.outcome = 'SUCCESS' THEN 'DONE'"
            + " WHEN mc.business_task_id IS NOT NULL THEN 'CLOSED_BY_OPERATOR'"
            + " ELSE 'SENDING' END";

    static final String ACTUAL_OUTCOME_CASE = "CASE"
            + " WHEN lr.id IS NULL THEN 'NOT_CONFIRMED'"
            + " WHEN lr.outcome = 'SUCCESS' THEN 'SUCCESS'"
            + " ELSE 'FAILURE' END";

    private static final String LIST_FROM = "FROM tasks t"
            + " JOIN users u ON u.id = t.initiator_id"
            + " LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id"
            + " LEFT JOIN received_results lr ON lr.id = t.latest_received_result_id"
            + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id";

    private final JdbcTemplate jdbc;

    public TaskQueryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Страница реестра. Для инициатора выборка ограничена его логином
     * (scope=mine применяется сервером принудительно); фильтры руководителя
     * действуют только в общем реестре.
     */
    public ListPage<TaskListRow> list(TaskListCriteria criteria) {
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (!criteria.managerView()) {
            where.append(" WHERE u.login = ?");
            args.add(criteria.initiatorLogin());
        }
        if (criteria.query() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append("(lower(t.title) LIKE '%' || lower(?) || '%' ESCAPE '\\'"
                    + " OR lower(t.description) LIKE '%' || lower(?) || '%' ESCAPE '\\')");
            String escaped = escapeLike(criteria.query());
            args.add(escaped);
            args.add(escaped);
        }
        if (criteria.managerView() && criteria.initiatorLoginFilter() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append("u.login = ?");
            args.add(criteria.initiatorLoginFilter());
        }
        if (criteria.managerView() && criteria.exchangeState() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append("q.exchange_state = ?");
            args.add(criteria.exchangeState());
        }
        if (criteria.managerView() && criteria.actualOutcome() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append(ACTUAL_OUTCOME_CASE).append(" = ?");
            args.add(criteria.actualOutcome());
        }
        if (criteria.managerView() && criteria.from() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append("t.created_at >= ?");
            args.add(Timestamp.from(criteria.from().toInstant()));
        }
        if (criteria.managerView() && criteria.to() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append("t.created_at <= ?");
            args.add(Timestamp.from(criteria.to().toInstant()));
        }
        if (criteria.status() != null) {
            where.append(where.isEmpty() ? " WHERE " : " AND ");
            where.append(USER_STATUS_CASE).append(" = ?");
            args.add(criteria.status());
        }

        Long total = jdbc.queryForObject("SELECT count(*)" + " " + LIST_FROM + where, Long.class, args.toArray());

        String direction = criteria.ascending() ? "ASC" : "DESC";
        String orderBy = " ORDER BY t.created_at " + direction + ", t.business_task_id " + direction;
        String sql = "SELECT t.business_task_id, t.title, t.created_at, u.login AS initiator_login,"
                + " t.origin_business_task_id, q.exchange_state,"
                + " " + USER_STATUS_CASE + " AS user_status,"
                + " " + ACTUAL_OUTCOME_CASE + " AS actual_outcome"
                + " " + LIST_FROM + where + orderBy + " LIMIT ? OFFSET ?";
        List<Object> pageArgs = new ArrayList<>(args);
        long offset = (long) criteria.page() * criteria.size();
        pageArgs.add((long) criteria.size());
        pageArgs.add(offset);
        List<TaskListRow> content = jdbc.query(sql, (rs, rowNum) -> new TaskListRow(
                rs.getObject("business_task_id", UUID.class),
                rs.getString("title"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("initiator_login"),
                rs.getObject("origin_business_task_id", UUID.class),
                rs.getString("exchange_state"),
                rs.getString("user_status"),
                rs.getString("actual_outcome")), pageArgs.toArray());
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /**
     * Факты карточки задания: бизнес-поля, приём, состояние очереди, актуальный
     * результат и ручное закрытие. Возвращает Optional.empty() для неизвестного
     * идентификатора — чужой UUID по этому запросу не отличим от отсутствующего.
     */
    public Optional<TaskFactRow> findTaskFacts(UUID businessTaskId) {
        String sql = "SELECT t.business_task_id, t.title, t.description, t.created_at,"
                + " t.origin_business_task_id, t.accepted_at, t.latest_received_result_id, t.initiator_id,"
                + " u.login AS initiator_login, q.exchange_state, q.last_error_class,"
                + " lr.outcome AS result_outcome, lr.payload::text AS result_payload, lr.error_message AS result_error,"
                + " mc.reason AS close_reason, mc.closed_at AS close_closed_at, cu.login AS close_by_login,"
                + " " + USER_STATUS_CASE + " AS user_status"
                + " FROM tasks t"
                + " JOIN users u ON u.id = t.initiator_id"
                + " LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id"
                + " LEFT JOIN received_results lr ON lr.id = t.latest_received_result_id"
                + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id"
                + " LEFT JOIN users cu ON cu.id = mc.closed_by"
                + " WHERE t.business_task_id = ?";
        return jdbc.query(sql, rs -> {
            if (!rs.next()) {
                return Optional.<TaskFactRow>empty();
            }
            return Optional.of(new TaskFactRow(
                    rs.getObject("business_task_id", UUID.class),
                    rs.getString("title"),
                    rs.getString("description"),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("origin_business_task_id", UUID.class),
                    rs.getObject("accepted_at", OffsetDateTime.class),
                    rs.getObject("initiator_id", UUID.class),
                    rs.getString("initiator_login"),
                    rs.getString("exchange_state"),
                    rs.getString("last_error_class"),
                    rs.getString("result_outcome"),
                    rs.getString("result_payload"),
                    rs.getString("result_error"),
                    rs.getString("close_reason"),
                    rs.getObject("close_closed_at", OffsetDateTime.class),
                    rs.getString("close_by_login"),
                    rs.getString("user_status")));
        }, businessTaskId);
    }

    /**
     * Проецируемые события истории задания в стабильном порядке
     * (occurred_at, id) с той же видимостью, что у ответа: внутренние события
     * очереди и технические сбои исключены для обеих ролей, ручной повтор —
     * только для руководителя.
     */
    public ListPage<HistoryRow> history(UUID businessTaskId, boolean managerView,
                                        boolean ascending, int page, int size) {
        String visibleTypes = managerView
                ? "('TASK_CREATED','ACCEPTED','PERMANENT_FAILURE','MANUALLY_CLOSED',"
                + "'RESULT_RECEIVED','RESULT_RECOVERED','RETRY_REQUESTED')"
                : "('TASK_CREATED','ACCEPTED','PERMANENT_FAILURE','MANUALLY_CLOSED',"
                + "'RESULT_RECEIVED','RESULT_RECOVERED')";
        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type IN " + visibleTypes,
                Long.class, businessTaskId);
        String direction = ascending ? "ASC" : "DESC";
        String sql = "SELECT h.id, h.event_type, h.occurred_at, h.actor_kind, h.actor_id,"
                + " au.login AS actor_login, h.reason, h.operation_id, h.received_result_id,"
                + " h.detail::text AS detail_json,"
                + " rr.result_id AS result_uuid, rr.outcome AS result_outcome, rr.error_message AS result_error"
                + " FROM task_history h"
                + " LEFT JOIN users au ON au.id = h.actor_id"
                + " LEFT JOIN received_results rr ON rr.id = h.received_result_id"
                + " WHERE h.business_task_id = ? AND h.event_type IN " + visibleTypes
                + " ORDER BY h.occurred_at " + direction + ", h.id " + direction
                + " LIMIT ? OFFSET ?";
        long offset = (long) page * size;
        List<HistoryRow> content = jdbc.query(sql, (rs, rowNum) -> new HistoryRow(
                rs.getLong("id"),
                rs.getString("event_type"),
                rs.getObject("occurred_at", OffsetDateTime.class),
                rs.getString("actor_kind"),
                rs.getString("actor_login"),
                rs.getString("reason"),
                rs.getObject("operation_id", UUID.class),
                rs.getString("detail_json"),
                rs.getObject("result_uuid", UUID.class),
                rs.getString("result_outcome"),
                rs.getString("result_error")), businessTaskId, (long) size, offset);
        return new ListPage<>(content, total == null ? 0 : total);
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * Критерии реестра: вид роли, фильтры и страница. Фильтры руководителя
     * применяются только при managerView; инициатору сервер принудительно
     * ограничивает выборку собственным логином.
     */
    public record TaskListCriteria(
            boolean managerView,
            String initiatorLogin,
            String query,
            String status,
            String initiatorLoginFilter,
            String exchangeState,
            String actualOutcome,
            OffsetDateTime from,
            OffsetDateTime to,
            boolean ascending,
            int page,
            int size) {
    }

    public record TaskListRow(UUID businessTaskId, String title, OffsetDateTime createdAt,
                              String initiatorLogin, UUID originBusinessTaskId, String exchangeState,
                              String userStatus, String actualOutcome) {
    }

    public record TaskFactRow(UUID businessTaskId, String title, String description, OffsetDateTime createdAt,
                              UUID originBusinessTaskId, OffsetDateTime acceptedAt, UUID initiatorId,
                              String initiatorLogin, String exchangeState, String lastErrorClass,
                              String resultOutcome, String resultPayload, String resultError,
                              String closeReason, OffsetDateTime closeClosedAt, String closeByLogin,
                              String userStatus) {
    }

    public record HistoryRow(long id, String eventType, OffsetDateTime occurredAt, String actorKind,
                             String actorLogin, String reason, UUID operationId, String detailJson,
                             UUID resultUuid, String resultOutcome, String resultError) {
    }

    public record ListPage<T>(List<T> content, long totalElements) {
    }
}
