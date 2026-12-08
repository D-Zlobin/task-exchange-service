package com.secreate.emulator.management.read;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Read-only чтение журналов эмулятора для консоли владельца. Все запросы —
 * только SELECT: журналы, счётчики и активный пресет не изменяются, внутренние
 * состояния основного приложения не читаются. Счётчики сводки — фактические
 * COUNT по таблицам эмулятора; ожидающие результаты считаются по фактическому
 * delivery_status журнала result (все записи, ещё не доставленные).
 */
@Service
@Transactional(readOnly = true)
public class ManagementReadService {

    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private static final String SORT_ASC = "ASC";
    private static final String SORT_DESC = "DESC";

    private static final Set<String> TASK_STATUSES = Set.of(
            "NOT_ACCEPTED", "ACCEPTED", "REJECTED_CONTENT", "EXECUTION_SUCCEEDED", "EXECUTION_FAILED");
    private static final Set<String> OPERATION_OUTCOMES = Set.of(
            "ACCEPTED", "TEMPORARY_ERROR", "PERMANENT_REJECTION");
    private static final Set<String> EXECUTION_OUTCOMES = Set.of("SUCCESS", "FAILURE");
    private static final Set<String> RESULT_OUTCOMES = Set.of("SUCCESS", "FAILURE");
    private static final Set<String> RESULT_SOURCES = Set.of("EXECUTION", "CORRECTED");
    private static final Set<String> DELIVERY_STATUSES = Set.of(
            "PENDING", "SCHEDULED_DELAY", "HELD", "DELIVERED");

    /** Контрактные поля сортировки реестра заданий (первое — по умолчанию). */
    private static final Map<String, String> TASK_SORT_COLUMNS = new LinkedHashMap<>();
    /** Контрактные поля сортировки журнала операций (первое — по умолчанию). */
    private static final Map<String, String> OPERATION_SORT_COLUMNS = new LinkedHashMap<>();
    /** Контрактные поля сортировки журнала исполнений (первое — по умолчанию). */
    private static final Map<String, String> EXECUTION_SORT_COLUMNS = new LinkedHashMap<>();
    /** Контрактные поля сортировки журнала результатов (первое — по умолчанию). */
    private static final Map<String, String> RESULT_SORT_COLUMNS = new LinkedHashMap<>();

    static {
        TASK_SORT_COLUMNS.put("createdAt", "t.created_at");
        TASK_SORT_COLUMNS.put("businessTaskId", "t.business_task_id");
        TASK_SORT_COLUMNS.put("status", "t.status");
        OPERATION_SORT_COLUMNS.put("receivedAt", "io.received_at");
        OPERATION_SORT_COLUMNS.put("operationId", "io.operation_id");
        OPERATION_SORT_COLUMNS.put("businessTaskId", "t.business_task_id");
        EXECUTION_SORT_COLUMNS.put("occurredAt", "e.completed_at");
        EXECUTION_SORT_COLUMNS.put("executionId", "e.id");
        EXECUTION_SORT_COLUMNS.put("businessTaskId", "t.business_task_id");
        RESULT_SORT_COLUMNS.put("sequence", "r.seq");
        RESULT_SORT_COLUMNS.put("occurredAt", "r.occurred_at");
        RESULT_SORT_COLUMNS.put("resultId", "r.result_id");
    }

    private static final RowMapper<ExternalTaskSummary> TASK_SUMMARY_ROW = (rs, rowNum) -> new ExternalTaskSummary(
            (UUID) rs.getObject("business_task_id"),
            rs.getString("title"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getString("status"),
            rs.getLong("operations_total"),
            (int) rs.getLong("executions_total"));

    private static final RowMapper<ExternalOperationEntry> OPERATION_ROW = (rs, rowNum) -> {
        String outcome = rs.getString("outcome");
        String rejectionReason = "PERMANENT_REJECTION".equals(outcome) ? rs.getString("error_message") : null;
        return new ExternalOperationEntry(
                (UUID) rs.getObject("operation_id"),
                (UUID) rs.getObject("business_task_id"),
                rs.getObject("received_at", OffsetDateTime.class),
                (UUID) rs.getObject("correlation_id"),
                outcome,
                rejectionReason);
    };

    private static final RowMapper<ExecutionEntry> EXECUTION_ROW = (rs, rowNum) -> new ExecutionEntry(
            rs.getLong("execution_id"),
            (UUID) rs.getObject("business_task_id"),
            rs.getString("outcome"),
            rs.getObject("occurred_at", OffsetDateTime.class));

    private static final RowMapper<ResultEntry> RESULT_ROW = (rs, rowNum) -> new ResultEntry(
            rs.getLong("seq"),
            (UUID) rs.getObject("result_id"),
            (UUID) rs.getObject("business_task_id"),
            (UUID) rs.getObject("origin_operation_id"),
            rs.getString("outcome"),
            rs.getString("source"),
            rs.getObject("occurred_at", OffsetDateTime.class),
            new ResultEntry.DeliveryInfo(
                    rs.getString("delivery_status"),
                    rs.getLong("attempts"),
                    rs.getObject("last_attempt_at", OffsetDateTime.class),
                    rs.getObject("delivered_at", OffsetDateTime.class)));

    private final JdbcTemplate jdbcTemplate;

    public ManagementReadService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Сводная панель: активный пресет из singleton-строки scenario_state и
     * независимые счётчики — точные COUNT по внешним журналам эмулятора.
     */
    public EmulatorStateView state() {
        String activeScenario = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class);
        long tasksReceived = count("SELECT count(*) FROM external_task");
        long operationsReceived = count("SELECT count(*) FROM incoming_operation");
        long executionsCompleted = count("SELECT count(*) FROM execution");
        long resultsPendingDelivery = count(
                "SELECT count(*) FROM result WHERE delivery_status <> 'DELIVERED'");
        return new EmulatorStateView(activeScenario, tasksReceived, operationsReceived,
                executionsCompleted, resultsPendingDelivery);
    }

    /**
     * Реестр внешних заданий: поиск по строковому представлению businessTaskId,
     * фильтр по внешнему состоянию, пагинация и сортировка по контракту.
     */
    public ExternalTasksPage tasks(String query, String status, Integer page, Integer size, String sort) {
        PageSpec pageSpec = pageSpec(page, size);
        SortSpec sortSpec = sortSpec(sort, TASK_SORT_COLUMNS);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (query != null && !query.isBlank()) {
            where.append(" AND t.business_task_id::text LIKE ?");
            params.add("%" + query.trim() + "%");
        }
        if (status != null && !status.isBlank()) {
            String value = status.trim();
            if (!TASK_STATUSES.contains(value)) {
                throw new ReadRequestException("status", "Недопустимое состояние задания: " + value);
            }
            where.append(" AND t.status = ?");
            params.add(value);
        }
        long totalElements = count("SELECT count(*) FROM external_task t" + where, params);
        List<ExternalTaskSummary> content = jdbcTemplate.query("""
                        SELECT t.business_task_id, t.title, t.created_at, t.status,
                               (SELECT count(*) FROM incoming_operation io WHERE io.task_id = t.id) AS operations_total,
                               (SELECT count(*) FROM execution ex WHERE ex.task_id = t.id) AS executions_total
                        FROM external_task t
                        """ + where + " ORDER BY " + sortSpec.column() + " " + sortSpec.direction()
                        + ", t.id " + sortSpec.direction() + " LIMIT ? OFFSET ?",
                TASK_SUMMARY_ROW, append(params, pageSpec.size(), pageSpec.offset()));
        return ExternalTasksPage.of(content, pageSpec.page(), pageSpec.size(), totalElements);
    }

    /**
     * Карточка внешнего задания с фактическим бизнес-исполнением (не более
     * одного на businessTaskId). Отсутствующее задание — 404.
     */
    public ExternalTaskDetail taskDetail(String businessTaskId) {
        UUID parsed = requireUuid(businessTaskId);
        List<ExternalTaskDetail> found = jdbcTemplate.query("""
                        SELECT t.business_task_id, t.title, t.description, t.created_at, t.status,
                               (SELECT count(*) FROM incoming_operation io WHERE io.task_id = t.id) AS operations_total,
                               (SELECT count(*) FROM execution ex WHERE ex.task_id = t.id) AS executions_total,
                               e.id AS execution_id, e.outcome AS execution_outcome,
                               e.completed_at AS execution_occurred_at
                        FROM external_task t
                        LEFT JOIN execution e ON e.task_id = t.id
                        WHERE t.business_task_id = ?
                        """,
                (rs, rowNum) -> {
                    Long executionId = (Long) rs.getObject("execution_id");
                    ExternalTaskDetail.ExecutionFact execution = executionId == null ? null
                            : new ExternalTaskDetail.ExecutionFact(
                            executionId, rs.getString("execution_outcome"),
                            rs.getObject("execution_occurred_at", OffsetDateTime.class));
                    return new ExternalTaskDetail(
                            (UUID) rs.getObject("business_task_id"),
                            rs.getString("title"),
                            rs.getString("description"),
                            rs.getObject("created_at", OffsetDateTime.class),
                            rs.getString("status"),
                            rs.getLong("operations_total"),
                            (int) rs.getLong("executions_total"),
                            execution);
                },
                parsed);
        if (found.isEmpty()) {
            throw new TaskNotFoundException(parsed);
        }
        return found.get(0);
    }

    /**
     * Внешний журнал входящих операций: отдельная запись с operationId на
     * каждую доставку; фильтры по businessTaskId и исходу операции.
     */
    public ExternalOperationsPage operations(String businessTaskId, String outcome, Integer page, Integer size,
                                             String sort) {
        PageSpec pageSpec = pageSpec(page, size);
        SortSpec sortSpec = sortSpec(sort, OPERATION_SORT_COLUMNS);
        UUID businessTaskFilter = optionalUuid(businessTaskId, "businessTaskId");
        String outcomeFilter = optionalEnum(outcome, "outcome", OPERATION_OUTCOMES);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (businessTaskFilter != null) {
            where.append(" AND t.business_task_id = ?");
            params.add(businessTaskFilter);
        }
        if (outcomeFilter != null) {
            where.append(" AND io.outcome = ?");
            params.add(outcomeFilter);
        }
        long totalElements = count(
                "SELECT count(*) FROM incoming_operation io JOIN external_task t ON t.id = io.task_id" + where,
                params);
        List<ExternalOperationEntry> content = jdbcTemplate.query("""
                        SELECT io.operation_id, t.business_task_id, io.received_at, io.correlation_id,
                               io.outcome, io.error_message
                        FROM incoming_operation io
                        JOIN external_task t ON t.id = io.task_id
                        """ + where + " ORDER BY " + sortSpec.column() + " " + sortSpec.direction()
                        + ", io.id " + sortSpec.direction() + " LIMIT ? OFFSET ?",
                OPERATION_ROW, append(params, pageSpec.size(), pageSpec.offset()));
        return ExternalOperationsPage.of(content, pageSpec.page(), pageSpec.size(), totalElements);
    }

    /**
     * Независимый журнал фактических бизнес-исполнений: фильтры по
     * businessTaskId и исходу исполнения.
     */
    public ExternalExecutionsPage executions(String businessTaskId, String outcome, Integer page, Integer size,
                                             String sort) {
        PageSpec pageSpec = pageSpec(page, size);
        SortSpec sortSpec = sortSpec(sort, EXECUTION_SORT_COLUMNS);
        UUID businessTaskFilter = optionalUuid(businessTaskId, "businessTaskId");
        String outcomeFilter = optionalEnum(outcome, "outcome", EXECUTION_OUTCOMES);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (businessTaskFilter != null) {
            where.append(" AND t.business_task_id = ?");
            params.add(businessTaskFilter);
        }
        if (outcomeFilter != null) {
            where.append(" AND e.outcome = ?");
            params.add(outcomeFilter);
        }
        long totalElements = count(
                "SELECT count(*) FROM execution e JOIN external_task t ON t.id = e.task_id" + where, params);
        List<ExecutionEntry> content = jdbcTemplate.query("""
                        SELECT e.id AS execution_id, t.business_task_id, e.outcome, e.completed_at AS occurred_at
                        FROM execution e
                        JOIN external_task t ON t.id = e.task_id
                        """ + where + " ORDER BY " + sortSpec.column() + " " + sortSpec.direction()
                        + ", e.id " + sortSpec.direction() + " LIMIT ? OFFSET ?",
                EXECUTION_ROW, append(params, pageSpec.size(), pageSpec.offset()));
        return ExternalExecutionsPage.of(content, pageSpec.page(), pageSpec.size(), totalElements);
    }

    /**
     * Журнал исходящих результатов: первичные и исправленные результаты с
     * монотонным sequence, сводка доставки (состояние, число попыток с
     * учётом намеренных дублей, время последней попытки и последней успешной
     * доставки). Только SELECT: журналы, состояния и счётчики не изменяются.
     * Фильтры — по заданию, исходу, происхождению и состоянию доставки.
     */
    public ExternalResultsPage results(String businessTaskId, String outcome, String source,
                                       String deliveryStatus, Integer page, Integer size, String sort) {
        PageSpec pageSpec = pageSpec(page, size);
        SortSpec sortSpec = sortSpec(sort, RESULT_SORT_COLUMNS);
        UUID businessTaskFilter = optionalUuid(businessTaskId, "businessTaskId");
        String outcomeFilter = optionalEnum(outcome, "outcome", RESULT_OUTCOMES);
        String sourceFilter = optionalEnum(source, "source", RESULT_SOURCES);
        String deliveryStatusFilter = optionalEnum(deliveryStatus, "deliveryStatus", DELIVERY_STATUSES);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (businessTaskFilter != null) {
            where.append(" AND t.business_task_id = ?");
            params.add(businessTaskFilter);
        }
        if (outcomeFilter != null) {
            where.append(" AND r.outcome = ?");
            params.add(outcomeFilter);
        }
        if (sourceFilter != null) {
            where.append(" AND r.source = ?");
            params.add(sourceFilter);
        }
        if (deliveryStatusFilter != null) {
            where.append(" AND r.delivery_status = ?");
            params.add(deliveryStatusFilter);
        }
        long totalElements = count(
                "SELECT count(*) FROM result r JOIN external_task t ON t.id = r.task_id" + where, params);
        List<ResultEntry> content = jdbcTemplate.query("""
                        SELECT r.seq, r.result_id, t.business_task_id, io.operation_id AS origin_operation_id,
                               r.outcome, r.source, r.occurred_at, r.delivery_status,
                               (SELECT count(*) FROM delivery_attempt da WHERE da.result_seq = r.seq) AS attempts,
                               (SELECT max(da.started_at) FROM delivery_attempt da WHERE da.result_seq = r.seq)
                                   AS last_attempt_at,
                               (SELECT max(da.finished_at) FROM delivery_attempt da
                                WHERE da.result_seq = r.seq AND da.status = 'SUCCESS') AS delivered_at
                        FROM result r
                        JOIN external_task t ON t.id = r.task_id
                        LEFT JOIN incoming_operation io ON io.id = r.origin_operation_id
                        """ + where + " ORDER BY " + sortSpec.column() + " " + sortSpec.direction()
                        + ", r.seq " + sortSpec.direction() + " LIMIT ? OFFSET ?",
                RESULT_ROW, append(params, pageSpec.size(), pageSpec.offset()));
        return ExternalResultsPage.of(content, pageSpec.page(), pageSpec.size(), totalElements);
    }

    private long count(String sql, List<Object> params) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, params.toArray());
        return value == null ? 0 : value;
    }

    private long count(String sql) {
        return count(sql, List.of());
    }

    private static PageSpec pageSpec(Integer page, Integer size) {
        int pageValue = page == null ? DEFAULT_PAGE : page;
        int sizeValue = size == null ? DEFAULT_SIZE : size;
        if (pageValue < 0) {
            throw new ReadRequestException("page", "Номер страницы не может быть отрицательным");
        }
        if (sizeValue < 1 || sizeValue > MAX_SIZE) {
            throw new ReadRequestException("size", "Размер страницы должен быть от 1 до " + MAX_SIZE);
        }
        return new PageSpec(pageValue, sizeValue, (long) pageValue * sizeValue);
    }

    private static SortSpec sortSpec(String sort, Map<String, String> allowedColumns) {
        String raw = sort == null || sort.isBlank()
                ? allowedColumns.keySet().iterator().next()
                : sort.trim();
        String[] parts = raw.split(",", -1);
        if (parts.length > 2) {
            throw new ReadRequestException("sort", "Формат сортировки: field[,asc|desc]");
        }
        String column = allowedColumns.get(parts[0].trim());
        if (column == null) {
            throw new ReadRequestException("sort", "Недопустимое поле сортировки: " + parts[0].trim());
        }
        String direction = SORT_DESC;
        if (parts.length == 2) {
            if (SORT_ASC.equalsIgnoreCase(parts[1].trim())) {
                direction = SORT_ASC;
            } else if (!SORT_DESC.equalsIgnoreCase(parts[1].trim())) {
                throw new ReadRequestException("sort", "Направление сортировки должно быть asc или desc");
            }
        }
        return new SortSpec(column, direction);
    }

    private static UUID requireUuid(String raw) {
        UUID parsed = optionalUuid(raw, "businessTaskId");
        if (parsed == null) {
            throw new ReadRequestException("businessTaskId", "businessTaskId обязателен");
        }
        return parsed;
    }

    private static UUID optionalUuid(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException exception) {
            throw new ReadRequestException(field, "Значение должно быть UUID");
        }
    }

    private static String optionalEnum(String raw, String field, Set<String> allowed) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (!allowed.contains(value)) {
            throw new ReadRequestException(field, "Недопустимое значение: " + value);
        }
        return value;
    }

    private static Object[] append(List<Object> params, int size, long offset) {
        List<Object> all = new ArrayList<>(params);
        all.add(size);
        all.add(offset);
        return all.toArray();
    }

    private record PageSpec(int page, int size, long offset) {
    }

    private record SortSpec(String column, String direction) {
    }
}
