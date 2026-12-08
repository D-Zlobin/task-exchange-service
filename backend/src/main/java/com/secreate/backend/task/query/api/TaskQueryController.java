package com.secreate.backend.task.query.api;

import com.secreate.backend.security.AuthenticatedUser;
import com.secreate.backend.security.Role;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.ErrorResponse;
import com.secreate.backend.task.command.api.FieldError;
import com.secreate.backend.task.query.domain.TaskQueryException;
import com.secreate.backend.task.query.domain.TaskQueryService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;

/**
 * Read API заданий: GET /api/tasks (реестр инициатора или общий реестр
 * руководителя), GET /api/tasks/{id} (карточка), GET /api/tasks/{id}/history
 * (пользовательская история). Роль берётся из Principal сессии
 * (AuthenticatedUser / Authentication authorities): матрица доступа
 * SecurityConfig уже ограничивает эти пути ролями INITIATOR и MANAGER,
 * оператор отклоняется до контроллера. Ответы ошибок — единый ErrorResponse
 * без stack trace и секретов.
 */
@RestController
@RequestMapping("/api/tasks")
public class TaskQueryController {

    private static final Logger log = LoggerFactory.getLogger(TaskQueryController.class);

    private final TaskQueryService service;

    public TaskQueryController(TaskQueryService service) {
        this.service = service;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listTasks(@RequestParam Map<String, String> params,
                                       Principal principal,
                                       HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal, path);
            return ResponseEntity.ok(service.list(login, isManager(principal), params));
        } catch (TaskQueryException e) {
            return error(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения реестра заданий", e);
            return error(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path, List.of());
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTask(@PathVariable("id") String taskId,
                                     Principal principal,
                                     HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal, path);
            return ResponseEntity.ok(service.details(login, isManager(principal), taskId));
        } catch (TaskQueryException e) {
            return error(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения карточки задания", e);
            return error(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path, List.of());
        }
    }

    @GetMapping(value = "/{id}/history", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTaskHistory(@PathVariable("id") String taskId,
                                            @RequestParam Map<String, String> params,
                                            Principal principal,
                                            HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal, path);
            return ResponseEntity.ok(service.history(login, isManager(principal), taskId, params));
        } catch (TaskQueryException e) {
            return error(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения истории задания", e);
            return error(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path, List.of());
        }
    }

    private String requireLogin(Principal principal, String path) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new TaskQueryException(401, ErrorCode.UNAUTHORIZED, "Требуется аутентифицированная сессия");
        }
        return principal.getName();
    }

    private boolean isManager(Principal principal) {
        if (principal instanceof AuthenticatedUser user) {
            return user.role() == Role.MANAGER;
        }
        if (principal instanceof Authentication authentication) {
            return authentication.getAuthorities().stream()
                    .anyMatch(authority -> "ROLE_MANAGER".equals(authority.getAuthority()));
        }
        return false;
    }

    private ResponseEntity<ErrorResponse> error(int status, ErrorCode code, String message,
                                                String path, List<FieldError> fieldErrors) {
        return ResponseEntity.status(status)
                .body(ErrorResponse.of(status, code, message, path, fieldErrors));
    }
}
