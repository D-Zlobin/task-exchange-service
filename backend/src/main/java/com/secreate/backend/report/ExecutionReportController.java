package com.secreate.backend.report;

import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Map;

/**
 * Отчёт фактического успеха (WP-04-02): GET /api/reports/executions (JSON с
 * пагинацией) и GET /api/reports/executions.csv (выгрузка без пагинации).
 * Оба представления строятся одним сервисом из одного dataset с одинаковыми
 * фильтрами и порядком. Матрица SecurityConfig уже ограничивает пути ролями
 * INITIATOR, OPERATOR и MANAGER; контроллер дополнительно требует
 * аутентифицированный Principal, а область выборки роли разрешается на
 * сервере (инициатор — только свои задания). Ответы ошибок — единый
 * ErrorResponse без stack trace и секретов.
 */
@RestController
@RequestMapping("/api/reports")
public class ExecutionReportController {

    private static final Logger log = LoggerFactory.getLogger(ExecutionReportController.class);
    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final ExecutionReportService service;

    public ExecutionReportController(ExecutionReportService service) {
        this.service = service;
    }

    @GetMapping(value = "/executions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> report(@RequestParam Map<String, String> params,
                                    Principal principal,
                                    HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            return ResponseEntity.ok(service.report(login, roleOf(principal), params));
        } catch (ExecutionReportException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка формирования отчёта фактического успеха", e);
            return internalError(path);
        }
    }

    /**
     * CSV-выгрузка. produces не ограничивается text/csv, чтобы ошибки
     * валидации и доступа отдавались единым JSON ErrorResponse; успешный
     * ответ явно помечается text/csv;charset=UTF-8.
     */
    @GetMapping("/executions.csv")
    public ResponseEntity<?> reportCsv(@RequestParam Map<String, String> params,
                                       Principal principal,
                                       HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            List<ExecutionReportItem> dataset = service.csvDataset(login, roleOf(principal), params);
            return ResponseEntity.ok()
                    .contentType(TEXT_CSV_UTF8)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"executions-report.csv\"")
                    .body(ExecutionReportCsv.render(dataset));
        } catch (ExecutionReportException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка формирования CSV-отчёта фактического успеха", e);
            return internalError(path);
        }
    }

    private String requireLogin(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new ExecutionReportException(401, ErrorCode.UNAUTHORIZED,
                    "Требуется аутентифицированная сессия");
        }
        return principal.getName();
    }

    /**
     * Роль из Principal сессии: AuthenticatedUser напрямую или authorities
     * Authentication. Нераспознанный principal получает минимальную область
     * (собственные данные), как инициатор.
     */
    private Role roleOf(Principal principal) {
        if (principal instanceof AuthenticatedUser user) {
            return user.role();
        }
        if (principal instanceof Authentication authentication) {
            for (var authority : authentication.getAuthorities()) {
                if ("ROLE_MANAGER".equals(authority.getAuthority())) {
                    return Role.MANAGER;
                }
                if ("ROLE_OPERATOR".equals(authority.getAuthority())) {
                    return Role.OPERATOR;
                }
            }
        }
        return Role.INITIATOR;
    }

    private ResponseEntity<ErrorResponse> error(ExecutionReportException e, String path) {
        return ResponseEntity.status(e.status())
                .body(ErrorResponse.of(e.status(), e.code(), e.getMessage(), path, e.fieldErrors()));
    }

    private ResponseEntity<ErrorResponse> internalError(String path) {
        return ResponseEntity.status(500)
                .body(ErrorResponse.of(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path));
    }
}
