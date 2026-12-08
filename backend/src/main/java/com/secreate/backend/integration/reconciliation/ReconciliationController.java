package com.secreate.backend.integration.reconciliation;

import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.api.ApiFieldError;
import com.secreate.backend.security.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * API сверки оператора (основной OpenAPI, тег Reconciliation):
 * POST /api/operator/reconciliation/run — ручной запуск вне расписания
 * (оператор; сознательно без Idempotency-Key, параллельные запуски
 * сериализуются курсорной блокировкой PostgreSQL) и
 * GET /api/operator/reconciliation/runs — история запусков с курсором,
 * счётчиками и расхождениями (оператор и руководитель, только чтение).
 * Матрица ролей закреплена в SecurityConfig; ответы ошибок — единый
 * ErrorResponse без stack trace и секретов.
 */
@RestController
@RequestMapping("/api/operator/reconciliation")
public class ReconciliationController {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationController.class);

    private final ReconciliationRunner runner;
    private final ReconciliationQueryService queryService;

    public ReconciliationController(ReconciliationRunner runner, ReconciliationQueryService queryService) {
        this.runner = runner;
        this.queryService = queryService;
    }

    @PostMapping(value = "/run", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> runReconciliation(@AuthenticationPrincipal AuthenticatedUser operator,
                                               HttpServletRequest request) {
        String path = request.getRequestURI();
        if (operator == null) {
            return error(401, "UNAUTHORIZED", "Требуется аутентифицированная сессия оператора", path, null);
        }
        try {
            ReconciliationRunView view = runner.run(ReconciliationRunner.Mode.MANUAL, operator.userId());
            return ResponseEntity.accepted().body(view);
        } catch (CursorLockTimeoutException e) {
            return error(409, "CONFLICT",
                    "Сверка уже выполняется другим запуском; повторите позже", path, null);
        } catch (RuntimeException e) {
            log.error("Неожиданная ошибка ручного запуска сверки", e);
            return error(500, "INTERNAL_ERROR", "Внутренняя ошибка сервера", path, null);
        }
    }

    @GetMapping(value = "/runs", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listReconciliationRuns(
            @RequestParam(name = "page", required = false) String page,
            @RequestParam(name = "size", required = false) String size,
            @RequestParam(name = "sort", required = false) String sort,
            HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            return ResponseEntity.ok(queryService.listRuns(page, size, sort));
        } catch (ReconciliationQueryService.ValidationException e) {
            return error(400, "VALIDATION_ERROR", e.getMessage(), path,
                    List.of(new ApiFieldError(e.field(), e.getMessage(), "INVALID_VALUE")));
        } catch (RuntimeException e) {
            log.error("Неожиданная ошибка чтения журнала сверок", e);
            return error(500, "INTERNAL_ERROR", "Внутренняя ошибка сервера", path, null);
        }
    }

    private ResponseEntity<ErrorResponse> error(int status, String code, String message,
                                                String path, List<ApiFieldError> fieldErrors) {
        ErrorResponse body = fieldErrors == null
                ? ErrorResponse.of(status, code, message, path)
                : ErrorResponse.withFieldErrors(status, code, message, path, fieldErrors);
        return ResponseEntity.status(status).body(body);
    }
}
