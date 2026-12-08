package com.secreate.backend.task.command.api;

import com.secreate.backend.task.command.domain.TaskCommandException;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.command.support.TaskCreateRequestBodyParser;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;

/**
 * POST /api/tasks — создание задания или повтор прежнего запроса
 * (OpenAPI createTask). Логин инициатора берётся из Principal активной
 * сессии: при интеграции WP-02-01 Principal — Authentication, getName()
 * содержит логин. Валидация выполняется до транзакции и не расходует ключ.
 */
@RestController
@RequestMapping("/api/tasks")
public class TaskCommandController {

    private static final Logger log = LoggerFactory.getLogger(TaskCommandController.class);

    private final TaskCommandService service;
    private final TaskCreateRequestBodyParser bodyParser = new TaskCreateRequestBodyParser();

    public TaskCommandController(TaskCommandService service) {
        this.service = service;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createTask(@RequestBody(required = false) String rawBody,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                        Principal principal,
                                        HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
                return error(401, ErrorCode.UNAUTHORIZED, "Требуется аутентифицированная сессия", path, List.of());
            }
            validateIdempotencyKey(idempotencyKey, path);
            TaskCreateRequest body = bodyParser.parse(rawBody);
            TaskCommandResult result = service.createOrReplay(principal.getName(), idempotencyKey, body);
            return ResponseEntity.status(result.created() ? 201 : 200).body(result.details());
        } catch (TaskCommandException e) {
            return error(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        } catch (Exception e) {
            log.error("Неожиданная ошибка создания задания", e);
            return error(500, ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка сервера", path, List.of());
        }
    }

    private void validateIdempotencyKey(String idempotencyKey, String path) {
        List<FieldError> errors = new ArrayList<>();
        if (idempotencyKey == null) {
            errors.add(new FieldError("Idempotency-Key", "Заголовок обязателен"));
        } else if (idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            errors.add(new FieldError("Idempotency-Key", "Длина заголовка должна быть от 1 до 255 символов"));
        }
        if (!errors.isEmpty()) {
            throw new TaskCommandException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса", errors);
        }
    }

    private ResponseEntity<ErrorResponse> error(int status, ErrorCode code, String message,
                                                String path, List<FieldError> fieldErrors) {
        return ResponseEntity.status(status)
                .body(ErrorResponse.of(status, code, message, path, fieldErrors));
    }
}
