package com.secreate.emulator.api.reconciliation;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only выдача результатов для периодической сверки основного backend
 * (GET /external-api/results, operationId externalGetReconciliationResults).
 * Параметры после/лимит разбираются вручную, чтобы любое нарушение контракта
 * отклонялось управляемым 400 по схеме ErrorResponse, а не общей ошибкой 500.
 * Доступ защищён сервисным токеном X-Service-Token цепочки /external-api/**.
 */
@RestController
@RequestMapping("/external-api")
public class ReconciliationResultsController {

    static final long DEFAULT_AFTER = 0;
    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 1000;

    private final ReconciliationResultsService reconciliationResultsService;

    public ReconciliationResultsController(ReconciliationResultsService reconciliationResultsService) {
        this.reconciliationResultsService = reconciliationResultsService;
    }

    @GetMapping("/results")
    public ReconciliationResultsResponse reconciliationResults(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "limit", required = false) String limit) {
        return reconciliationResultsService.resultsAfter(parseAfter(after), parseLimit(limit));
    }

    private static long parseAfter(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_AFTER;
        }
        long value = parseLong(raw.trim(), "after", "Значение after должно быть целым числом не меньше 0");
        if (value < 0) {
            throw new ReconciliationRequestException("after", "Значение after должно быть целым числом не меньше 0");
        }
        return value;
    }

    private static int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LIMIT;
        }
        long value = parseLong(raw.trim(), "limit",
                "Размер выборки limit должен быть целым числом от 1 до " + MAX_LIMIT);
        if (value < 1 || value > MAX_LIMIT) {
            throw new ReconciliationRequestException("limit",
                    "Размер выборки limit должен быть целым числом от 1 до " + MAX_LIMIT);
        }
        return (int) value;
    }

    private static long parseLong(String raw, String field, String message) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException exception) {
            throw new ReconciliationRequestException(field, message);
        }
    }
}
