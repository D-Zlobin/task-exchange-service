package com.secreate.backend.report.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Единый источник отчёта фактического успеха и счётчика dashboard (WP-04-02,
 * WP-04-03): критерий актуальности — только указатель
 * tasks.latest_received_result_id на запись received_results с исходом
 * SUCCESS (main-db §3.3, §7, §8). Подтверждение приёма и ручное закрытие сами
 * по себе в выборку не попадают; замена актуальной записи на FAILURE
 * исключает задание до нового успеха; поздний успех после ручного закрытия
 * включается с признаком и данными закрытия. Периодный фильтр — по
 * received_at актуальной записи (main-db §8). Только SELECT; состояние не
 * изменяется, записи при пустой БД не создаются.
 */
public class ExecutionReportRepository {

    /**
     * Общий источник актуального успеха: задание попадает в выборку ровно один
     * раз (по указателю актуальности), дубли received_results не плодят строк.
     */
    private static final String ACTUAL_SUCCESS_FROM = "FROM tasks t"
            + " JOIN users u ON u.id = t.initiator_id"
            + " JOIN received_results lr ON lr.id = t.latest_received_result_id AND lr.outcome = 'SUCCESS'"
            + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id";

    private static final String REPORT_COLUMNS = "SELECT t.business_task_id, t.title,"
            + " u.login AS initiator_login, lr.occurred_at, lr.received_at AS succeeded_at,"
            + " (mc.business_task_id IS NOT NULL) AS manual_close_preceded,"
            + " mc.closed_at AS manual_closed_at, mc.reason AS manual_close_reason";

    private static final RowMapper<ReportRow> ROW_MAPPER = (rs, rowNum) -> new ReportRow(
            rs.getObject("business_task_id", UUID.class),
            rs.getString("title"),
            rs.getString("initiator_login"),
            rs.getObject("occurred_at", OffsetDateTime.class),
            rs.getObject("succeeded_at", OffsetDateTime.class),
            rs.getBoolean("manual_close_preceded"),
            rs.getObject("manual_closed_at", OffsetDateTime.class),
            rs.getString("manual_close_reason"));

    private final JdbcTemplate jdbc;

    public ExecutionReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Страница отчёта. Сортировка приходит разрешённой через whitelist
     * сервиса (выражение колонки и направление), параметры фильтров — только
     * bind-переменные; детерминированный tiebreaker по business_task_id.
     */
    public ListPage<ReportRow> page(ReportCriteria criteria, String orderColumn, boolean ascending,
                                    int page, int size) {
        Filter filter = filter(criteria);
        Long total = jdbc.queryForObject("SELECT count(*) " + ACTUAL_SUCCESS_FROM + filter.where(),
                Long.class, filter.args().toArray());
        StringBuilder sql = new StringBuilder(REPORT_COLUMNS + " " + ACTUAL_SUCCESS_FROM + filter.where()
                + " ORDER BY " + orderColumn + (ascending ? " ASC" : " DESC")
                + ", t.business_task_id " + (ascending ? "ASC" : "DESC")
                + " LIMIT ? OFFSET ?");
        List<Object> pageArgs = new ArrayList<>(filter.args());
        pageArgs.add((long) size);
        pageArgs.add((long) page * size);
        List<ReportRow> content = jdbc.query(sql.toString(), ROW_MAPPER, pageArgs.toArray());
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /**
     * Полный dataset отчёта без пагинации для CSV: те же фильтры и тот же
     * порядок, что у JSON-страницы (контракт executions.csv не принимает
     * sort/page/size).
     */
    public List<ReportRow> all(ReportCriteria criteria, String orderColumn, boolean ascending) {
        Filter filter = filter(criteria);
        String sql = REPORT_COLUMNS + " " + ACTUAL_SUCCESS_FROM + filter.where()
                + " ORDER BY " + orderColumn + (ascending ? " ASC" : " DESC")
                + ", t.business_task_id " + (ascending ? "ASC" : "DESC");
        return jdbc.query(sql, ROW_MAPPER, filter.args().toArray());
    }

    /**
     * Счётчик фактически успешных заданий для dashboard руководителя
     * (ActualSuccessQuery): тот же критерий актуального успеха без фильтров,
     * что даёт totalElements общего отчёта без параметров.
     */
    public long countActualSuccess() {
        Long total = jdbc.queryForObject("SELECT count(*) " + ACTUAL_SUCCESS_FROM, Long.class);
        return total == null ? 0 : total;
    }

    private Filter filter(ReportCriteria criteria) {
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        appendFilter(where, args, "u.login = ?", criteria.initiatorLogin());
        if (criteria.from() != null) {
            appendFilter(where, args, "lr.received_at >= ?", Timestamp.from(criteria.from().toInstant()));
        }
        if (criteria.to() != null) {
            appendFilter(where, args, "lr.received_at <= ?", Timestamp.from(criteria.to().toInstant()));
        }
        return new Filter(where.toString(), args);
    }

    private static void appendFilter(StringBuilder where, List<Object> args, String condition, Object value) {
        if (value == null) {
            return;
        }
        where.append(where.isEmpty() ? " WHERE " : " AND ").append(condition);
        args.add(value);
    }

    private record Filter(String where, List<Object> args) {
    }

    /**
     * Критерии отчёта: инициатор — уже разрешённый сервисом фильтр по логину
     * (для инициатора принудительно собственный логин, для оператора и
     * руководителя — необязательный параметр), период — границы received_at
     * актуального успешного результата (UTC).
     */
    public record ReportCriteria(
            String initiatorLogin,
            OffsetDateTime from,
            OffsetDateTime to) {
    }

    public record ReportRow(UUID businessTaskId, String title, String initiatorLogin,
                            OffsetDateTime occurredAt, OffsetDateTime succeededAt,
                            boolean manualClosePreceded, OffsetDateTime manualClosedAt,
                            String manualCloseReason) {

        /** Все времена отчёта нормализуются к UTC независимо от настроек драйвера. */
        public ReportRow normalizedToUtc() {
            return new ReportRow(businessTaskId, title, initiatorLogin,
                    occurredAt == null ? null : occurredAt.withOffsetSameInstant(ZoneOffset.UTC),
                    succeededAt == null ? null : succeededAt.withOffsetSameInstant(ZoneOffset.UTC),
                    manualClosePreceded,
                    manualClosedAt == null ? null : manualClosedAt.withOffsetSameInstant(ZoneOffset.UTC),
                    manualCloseReason);
        }
    }

    public record ListPage<T>(List<T> content, long totalElements) {
    }
}
