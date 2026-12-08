package com.secreate.backend.dashboard;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;

/**
 * GET /api/dashboard — сводные показатели руководителя (OpenAPI Dashboard).
 * Только чтение; доступ ограничен ролью MANAGER матрицей SecurityConfig.
 * Ответ не содержит технических деталей и секретов; ошибки — единый
 * ErrorResponse без stack trace.
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private static final Logger log = LoggerFactory.getLogger(DashboardController.class);

    private final DashboardService service;

    public DashboardController(DashboardService service) {
        this.service = service;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getDashboard(Principal principal, HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
                throw new DashboardException(401, ErrorCode.UNAUTHORIZED,
                        "Требуется аутентифицированная сессия");
            }
            return ResponseEntity.ok(service.getDashboard());
        } catch (DashboardException e) {
            return error(e.status(), e.code(), e.getMessage(), path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения сводных показателей", e);
            return error(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path);
        }
    }

    private ResponseEntity<ErrorResponse> error(int status, ErrorCode code, String message, String path) {
        return ResponseEntity.status(status)
                .body(ErrorResponse.of(status, code, message, path, List.of()));
    }
}
