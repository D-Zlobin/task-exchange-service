package com.secreate.backend.integration.reconciliation;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Чтение журнала запусков сверки для GET /api/operator/reconciliation/runs
 * (схема ReconciliationRunPage): пагинация page/size (0-based, size 1..100,
 * по умолчанию 20) и сортировка по whitelist-полям startedAt/finishedAt —
 * произвольные колонки в SQL не попадают. Нарушения параметров отклоняются
 * ValidationException с полем, без stack trace.
 */
public class ReconciliationQueryService {

    /** Ошибка валидации параметров запроса (HTTP 400). */
    public static class ValidationException extends RuntimeException {
        private final String field;

        public ValidationException(String field, String message) {
            super(message);
            this.field = field;
        }

        public String field() {
            return field;
        }
    }

    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "startedAt", "started_at",
            "finishedAt", "finished_at");
    private static final Pattern SORT_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9]*,(asc|desc)$");
    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private final ReconciliationRepository repository;

    public ReconciliationQueryService(ReconciliationRepository repository) {
        this.repository = repository;
    }

    public ReconciliationRunPageView listRuns(String pageParam, String sizeParam, String sortParam) {
        int page = parseInt(pageParam, "page", DEFAULT_PAGE, 0, Integer.MAX_VALUE,
                "Номер страницы должен быть целым числом не меньше 0");
        int size = parseInt(sizeParam, "size", DEFAULT_SIZE, 1, MAX_SIZE,
                "Размер страницы должен быть целым числом от 1 до " + MAX_SIZE);
        Sort sort = parseSort(sortParam);

        long total = repository.countRuns();
        int totalPages = (int) Math.ceil((double) total / size);
        List<ReconciliationRunView> content = repository
                .listRuns(size, page * size, sort.column(), sort.ascending())
                .stream()
                .map(row -> new ReconciliationRunView(
                        row.runId(),
                        row.startedAt(),
                        row.finishedAt(),
                        row.status(),
                        Long.toString(row.effectiveCursor()),
                        row.fetchedCount(),
                        repository.findingsForRun(row.runId()).stream()
                                .map(finding -> new ReconciliationRunView.Discrepancy(
                                        finding.type(), finding.businessTaskId(),
                                        finding.resultId(), finding.detail()))
                                .toList()))
                .toList();
        return new ReconciliationRunPageView(page, size, total, totalPages, content);
    }

    private int parseInt(String raw, String field, int defaultValue, int min, int max, String message) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new ValidationException(field, message);
        }
        if (value < min || value > max) {
            throw new ValidationException(field, message);
        }
        return (int) value;
    }

    private Sort parseSort(String raw) {
        String value = raw == null || raw.isBlank() ? "startedAt,desc" : raw.trim();
        if (!SORT_PATTERN.matcher(value).matches()) {
            throw new ValidationException("sort",
                    "Сортировка должна быть в формате поле,(asc|desc), например startedAt,desc");
        }
        String[] parts = value.split(",");
        String column = SORT_COLUMNS.get(parts[0]);
        if (column == null) {
            throw new ValidationException("sort",
                    "Сортировка доступна только по полям startedAt и finishedAt");
        }
        return new Sort(column, "asc".equals(parts[1]));
    }

    private record Sort(String column, boolean ascending) {
    }
}
