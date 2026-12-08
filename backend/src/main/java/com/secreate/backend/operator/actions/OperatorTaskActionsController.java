package com.secreate.backend.operator.actions;

import com.secreate.backend.operator.read.OperatorTaskNotFoundException;
import com.secreate.backend.operator.read.OperatorTaskReadService;
import com.secreate.backend.security.api.ApiFieldError;
import com.secreate.backend.security.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Ручные действия оператора POST /api/operator/tasks/{id}/retry и
 * POST /api/operator/tasks/{id}/manual-close (OpenAPI retryTask,
 * closeTaskManually). Логин оператора берётся из Principal активной сессии
 * (роль OPERATOR обеспечивает цепочка безопасности), Idempotency-Key
 * обязателен (1..255). Ответ 200 — техническая карточка задания из
 * operator/read (WP-03-11): и для свежего действия, и для идемпотентного
 * повтора; собственной проекции пакет не строит.
 */
@RestController
@RequestMapping("/api/operator/tasks")
public class OperatorTaskActionsController {

    private static final Logger log = LoggerFactory.getLogger(OperatorTaskActionsController.class);

    private final OperatorTaskActionService actionService;
    private final OperatorTaskReadService readService;
    private final ManualCloseRequestParser closeParser = new ManualCloseRequestParser();

    public OperatorTaskActionsController(OperatorTaskActionService actionService,
                                         OperatorTaskReadService readService) {
        this.actionService = actionService;
        this.readService = readService;
    }

    @PostMapping(value = "/{id}/retry", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> retry(@PathVariable("id") String rawTaskId,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                   Principal principal,
                                   HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            UUID taskId = parseTaskId(rawTaskId);
            validateIdempotencyKey(idempotencyKey);
            OperatorTaskActionService.ActionResult result = actionService.retry(login, taskId, idempotencyKey);
            return ResponseEntity.ok(readService.details(result.businessTaskId()));
        } catch (OperatorTaskActionException e) {
            return error(e, path);
        } catch (OperatorTaskNotFoundException e) {
            return notFound(path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка ручного повтора задания", e);
            return internalError(path);
        }
    }

    @PostMapping(value = "/{id}/manual-close", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> manualClose(@PathVariable("id") String rawTaskId,
                                         @RequestBody(required = false) String rawBody,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                         Principal principal,
                                         HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            UUID taskId = parseTaskId(rawTaskId);
            validateIdempotencyKey(idempotencyKey);
            ManualCloseRequestParser.ManualCloseRequest body = closeParser.parse(rawBody);
            OperatorTaskActionService.ActionResult result =
                    actionService.manualClose(login, taskId, idempotencyKey, body.reason());
            return ResponseEntity.ok(readService.details(result.businessTaskId()));
        } catch (OperatorTaskActionException e) {
            return error(e, path);
        } catch (OperatorTaskNotFoundException e) {
            return notFound(path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка ручного закрытия задания", e);
            return internalError(path);
        }
    }

    private String requireLogin(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new OperatorTaskActionException(401, "UNAUTHORIZED", "Требуется аутентифицированная сессия");
        }
        return principal.getName();
    }

    private UUID parseTaskId(String rawTaskId) {
        try {
            return UUID.fromString(rawTaskId);
        } catch (IllegalArgumentException e) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR", "Ошибка валидации запроса",
                    List.of(new ApiFieldError("id", "Идентификатор задания должен быть UUID", null)));
        }
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        List<ApiFieldError> errors = new ArrayList<>();
        if (idempotencyKey == null) {
            errors.add(new ApiFieldError("Idempotency-Key", "Заголовок обязателен", null));
        } else if (idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            errors.add(new ApiFieldError("Idempotency-Key",
                    "Длина заголовка должна быть от 1 до 255 символов", null));
        }
        if (!errors.isEmpty()) {
            throw new OperatorTaskActionException(400, "VALIDATION_ERROR", "Ошибка валидации запроса", errors);
        }
    }

    private ResponseEntity<ErrorResponse> error(OperatorTaskActionException e, String path) {
        ErrorResponse body = e.fieldErrors().isEmpty()
                ? ErrorResponse.of(e.status(), e.code(), e.getMessage(), path)
                : ErrorResponse.withFieldErrors(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        return ResponseEntity.status(e.status()).body(body);
    }

    private ResponseEntity<ErrorResponse> notFound(String path) {
        return ResponseEntity.status(404)
                .body(ErrorResponse.of(404, "NOT_FOUND", "Задание не найдено", path));
    }

    private ResponseEntity<ErrorResponse> internalError(String path) {
        return ResponseEntity.status(500)
                .body(ErrorResponse.of(500, "INTERNAL_ERROR", "Внутренняя ошибка сервера", path));
    }
}
