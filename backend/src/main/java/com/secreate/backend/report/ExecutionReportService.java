package com.secreate.backend.report;

import com.secreate.backend.report.persistence.ExecutionReportRepository;
import com.secreate.backend.report.persistence.ExecutionReportRepository.ListPage;
import com.secreate.backend.report.persistence.ExecutionReportRepository.ReportCriteria;
import com.secreate.backend.report.persistence.ExecutionReportRepository.ReportRow;
import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Отчёт фактического успеха (WP-04-02): единая валидация параметров и один
 * dataset для JSON и CSV. Инициатор всегда получает только собственные
 * задания (scope=mine применяется сервером независимо от переданных
 * scope/initiator), оператор и руководитель — общий отчёт с фильтром по
 * инициатору. Период фильтрует received_at актуального успешного результата.
 * Реализует {@link ActualSuccessQuery} тем же критерием актуального успеха
 * для dashboard WP-04-03; отдельной отчётной логики не создаётся.
 */
public class ExecutionReportService implements ActualSuccessQuery {

    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final int MAX_INITIATOR_LENGTH = 64;
    private static final String DEFAULT_SORT_FIELD = "createdAt";

    /** Whitelist сортировки отчёта: контрактное поле → выражение колонки. */
    private static final Map<String, String> SORT_COLUMNS = new LinkedHashMap<>();

    static {
        SORT_COLUMNS.put("createdAt", "t.created_at");
        SORT_COLUMNS.put("occurredAt", "lr.occurred_at");
        SORT_COLUMNS.put("succeededAt", "lr.received_at");
    }

    private final ExecutionReportRepository repository;

    public ExecutionReportService(ExecutionReportRepository repository) {
        this.repository = repository;
    }

    /** Страница JSON-отчёта с фильтрами, сортировкой и пагинацией контракта. */
    public ExecutionReportPage report(String callerLogin, Role callerRole, Map<String, String> params) {
        PageRequest pageRequest = parsePageRequest(params);
        ReportCriteria criteria = criteria(callerLogin, callerRole, params);
        ListPage<ReportRow> result = repository.page(criteria, pageRequest.sortColumn(),
                pageRequest.ascending(), pageRequest.page(), pageRequest.size());
        List<ExecutionReportItem> content = result.content().stream().map(this::toItem).toList();
        return new ExecutionReportPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    /**
     * CSV-выгрузка: те же фильтры и тот же порядок, что у JSON-отчёта с
     * параметрами по умолчанию, но без пагинации (контракт executions.csv не
     * принимает sort/page/size).
     */
    public List<ExecutionReportItem> csvDataset(String callerLogin, Role callerRole, Map<String, String> params) {
        ReportCriteria criteria = criteria(callerLogin, callerRole, params);
        return repository.all(criteria, SORT_COLUMNS.get(DEFAULT_SORT_FIELD), false).stream()
                .map(this::toItem)
                .toList();
    }

    /** Счётчик фактически успешных заданий dashboard: тот же критерий актуального успеха. */
    @Override
    public long countActualSuccess() {
        return repository.countActualSuccess();
    }

    /**
     * Общие фильтры JSON и CSV. Для инициатора область принудительно сводится
     * к собственному логину: параметры scope и initiator на сервере не
     * расширяют выборку. scope вне enum контракта отклоняется как ошибка
     * валидации для любой роли.
     */
    private ReportCriteria criteria(String callerLogin, Role callerRole, Map<String, String> params) {
        scopeParam(params);
        OffsetDateTime from = dateTimeParam(params, "from");
        OffsetDateTime to = dateTimeParam(params, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "Нижняя граница периода не должна быть позже верхней");
        }
        String initiatorFilter = stringParam(params, "initiator", MAX_INITIATOR_LENGTH);
        if (callerRole == Role.INITIATOR) {
            initiatorFilter = callerLogin;
        }
        return new ReportCriteria(initiatorFilter, from, to);
    }

    private ExecutionReportItem toItem(ReportRow row) {
        ReportRow utc = row.normalizedToUtc();
        return new ExecutionReportItem(utc.businessTaskId(), utc.title(), utc.initiatorLogin(),
                utc.occurredAt(), utc.succeededAt(), utc.manualClosePreceded(),
                utc.manualClosedAt(), utc.manualCloseReason());
    }

    private void scopeParam(Map<String, String> params) {
        String value = param(params, "scope");
        if (value != null && !value.equals("mine") && !value.equals("all")) {
            throw validation("scope", "Допустимые значения области выборки: mine, all");
        }
    }

    private PageRequest parsePageRequest(Map<String, String> params) {
        List<FieldError> errors = new ArrayList<>();
        int page = DEFAULT_PAGE;
        int size = DEFAULT_SIZE;
        String rawPage = param(params, "page");
        if (rawPage != null) {
            Integer parsed = tryParseInt(rawPage);
            if (parsed == null || parsed < 0) {
                errors.add(new FieldError("page", "Номер страницы должен быть неотрицательным целым числом"));
            } else {
                page = parsed;
            }
        }
        String rawSize = param(params, "size");
        if (rawSize != null) {
            Integer parsed = tryParseInt(rawSize);
            if (parsed == null || parsed < 1 || parsed > MAX_SIZE) {
                errors.add(new FieldError("size", "Размер страницы должен быть целым числом от 1 до " + MAX_SIZE));
            } else {
                size = parsed;
            }
        }
        String sortColumn = SORT_COLUMNS.get(DEFAULT_SORT_FIELD);
        boolean ascending = false;
        String rawSort = param(params, "sort");
        if (rawSort != null) {
            String[] parts = rawSort.split(",", -1);
            String requested = SORT_COLUMNS.get(parts[0]);
            if (requested == null || parts.length > 2) {
                errors.add(new FieldError("sort",
                        "Допустимые поля сортировки: " + String.join(", ", SORT_COLUMNS.keySet())));
            } else if (parts.length == 2 && !parts[1].equals("asc") && !parts[1].equals("desc")) {
                errors.add(new FieldError("sort", "Направление сортировки: asc или desc"));
            } else {
                sortColumn = requested;
                ascending = parts.length == 2 && parts[1].equals("asc");
            }
        }
        if (!errors.isEmpty()) {
            throw new ExecutionReportException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса", errors);
        }
        return new PageRequest(page, size, ascending, sortColumn);
    }

    private String stringParam(Map<String, String> params, String name, int maxLength) {
        String value = param(params, name);
        if (value != null && value.length() > maxLength) {
            throw validation(name, "Длина параметра не должна превышать " + maxLength);
        }
        return value;
    }

    private OffsetDateTime dateTimeParam(Map<String, String> params, String name) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw validation(name, "Параметр должен быть временем в формате ISO-8601");
        }
    }

    private ExecutionReportException validation(String field, String message) {
        return new ExecutionReportException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса",
                List.of(new FieldError(field, message)));
    }

    private Integer tryParseInt(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String param(Map<String, String> params, String name) {
        String value = params.get(name);
        return value == null || value.isBlank() ? null : value;
    }

    private int totalPages(long totalElements, int size) {
        return size == 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, (totalElements + size - 1) / size);
    }

    private record PageRequest(int page, int size, boolean ascending, String sortColumn) {
    }
}
