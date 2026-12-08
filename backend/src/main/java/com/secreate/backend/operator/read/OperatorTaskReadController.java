package com.secreate.backend.operator.read;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.ErrorResponse;
import com.secreate.backend.task.command.api.FieldError;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read API оператора: GET /api/operator/tasks (общий реестр и очередь
 * проблем), GET /api/operator/tasks/{id} (техническая карточка),
 * GET /api/operator/tasks/{id}/operations (журнал доставки),
 * GET /api/operator/tasks/{id}/results (хронология результатов в порядке
 * получения). Матрица SecurityConfig уже ограничивает пути ролью OPERATOR;
 * контроллер дополнительно требует аутентифицированный Principal. Ответы
 * ошибок — единый ErrorResponse без stack trace и секретов.
 */
@RestController
@RequestMapping("/api/operator/tasks")
public class OperatorTaskReadController {

    private static final Logger log = LoggerFactory.getLogger(OperatorTaskReadController.class);

    private final OperatorTaskReadService service;

    public OperatorTaskReadController(OperatorTaskReadService service) {
        this.service = service;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listTasks(@RequestParam Map<String, String> params,
                                       Principal principal,
                                       HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.list(params));
        } catch (OperatorReadException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения технического реестра заданий", e);
            return internalError(path);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTask(@PathVariable("id") String taskId,
                                     Principal principal,
                                     HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.details(parseTaskId(taskId)));
        } catch (OperatorReadException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения технической карточки задания", e);
            return internalError(path);
        }
    }

    @GetMapping(value = "/{id}/operations", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTaskOperations(@PathVariable("id") String taskId,
                                               @RequestParam Map<String, String> params,
                                               Principal principal,
                                               HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.operations(parseTaskId(taskId), params));
        } catch (OperatorReadException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения журнала операций задания", e);
            return internalError(path);
        }
    }

    @GetMapping(value = "/{id}/results", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getTaskResults(@PathVariable("id") String taskId,
                                            @RequestParam Map<String, String> params,
                                            Principal principal,
                                            HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.results(parseTaskId(taskId), params));
        } catch (OperatorReadException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения хронологии результатов задания", e);
            return internalError(path);
        }
    }

    private void requireLogin(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new OperatorReadException(401, ErrorCode.UNAUTHORIZED,
                    "Требуется аутентифицированная сессия");
        }
    }

    private UUID parseTaskId(String rawTaskId) {
        try {
            return UUID.fromString(rawTaskId);
        } catch (IllegalArgumentException e) {
            throw new OperatorReadException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса",
                    List.of(new FieldError("id", "Идентификатор задания должен быть UUID")));
        }
    }

    private ResponseEntity<ErrorResponse> error(OperatorReadException e, String path) {
        return ResponseEntity.status(e.status())
                .body(ErrorResponse.of(e.status(), e.code(), e.getMessage(), path, e.fieldErrors()));
    }

    private ResponseEntity<ErrorResponse> internalError(String path) {
        return ResponseEntity.status(500)
                .body(ErrorResponse.of(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path));
    }
}
