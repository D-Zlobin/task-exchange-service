package com.secreate.backend.integration.inbounderrors;

import com.secreate.backend.security.api.ApiFieldError;
import com.secreate.backend.security.api.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * API жизненного цикла входящих ошибок: GET /api/operator/inbound-errors
 * (общий реестр), GET /api/operator/inbound-errors/{id} (карточка),
 * POST .../{id}/reprocess и POST .../{id}/resolve (операции
 * listInboundErrors, getInboundError, reprocessInboundError,
 * resolveInboundError основного OpenAPI). Матрица SecurityConfig уже
 * ограничивает чтение ролями OPERATOR/MANAGER, а изменяющие действия — ролью
 * OPERATOR; контроллер дополнительно требует аутентифицированный Principal.
 * Идентификатор пути — публичный UUID записи (V6). Ответы ошибок — единый
 * ErrorResponse без stack trace и секретов.
 */
@RestController
@RequestMapping("/api/operator/inbound-errors")
public class InboundErrorsController {

    private static final Logger log = LoggerFactory.getLogger(InboundErrorsController.class);

    private final InboundErrorService service;
    private final ResolveInboundErrorRequestParser resolveParser = new ResolveInboundErrorRequestParser();

    public InboundErrorsController(InboundErrorService service) {
        this.service = service;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> list(@RequestParam Map<String, String> params,
                                  Principal principal,
                                  HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.list(params));
        } catch (InboundErrorException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения реестра входящих ошибок", e);
            return internalError(path);
        }
    }

    @GetMapping(value = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> details(@PathVariable("id") String rawErrorId,
                                     Principal principal,
                                     HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            requireLogin(principal);
            return ResponseEntity.ok(service.details(parseErrorId(rawErrorId)));
        } catch (InboundErrorException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка чтения карточки входящей ошибки", e);
            return internalError(path);
        }
    }

    @PostMapping(value = "/{id}/reprocess", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> reprocess(@PathVariable("id") String rawErrorId,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                       Principal principal,
                                       HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            UUID errorId = parseErrorId(rawErrorId);
            validateIdempotencyKey(idempotencyKey);
            return ResponseEntity.ok(service.reprocess(login, errorId, idempotencyKey));
        } catch (InboundErrorException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка повторной обработки входящей ошибки", e);
            return internalError(path);
        }
    }

    @PostMapping(value = "/{id}/resolve", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> resolve(@PathVariable("id") String rawErrorId,
                                     @RequestBody(required = false) String rawBody,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                     Principal principal,
                                     HttpServletRequest request) {
        String path = request.getRequestURI();
        try {
            String login = requireLogin(principal);
            UUID errorId = parseErrorId(rawErrorId);
            validateIdempotencyKey(idempotencyKey);
            ResolveInboundErrorRequestParser.ResolveInboundErrorRequest body = resolveParser.parse(rawBody);
            return ResponseEntity.ok(service.resolve(login, errorId, idempotencyKey, body.reason()));
        } catch (InboundErrorException e) {
            return error(e, path);
        } catch (Exception e) {
            log.error("Неожиданная ошибка ручного разрешения входящей ошибки", e);
            return internalError(path);
        }
    }

    private String requireLogin(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new InboundErrorException(401, "UNAUTHORIZED", "Требуется аутентифицированная сессия");
        }
        return principal.getName();
    }

    private UUID parseErrorId(String rawErrorId) {
        try {
            return UUID.fromString(rawErrorId);
        } catch (IllegalArgumentException e) {
            throw new InboundErrorException(400, "VALIDATION_ERROR", "Ошибка валидации запроса",
                    List.of(new ApiFieldError("id", "Идентификатор входящей ошибки должен быть UUID", null)));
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
            throw new InboundErrorException(400, "VALIDATION_ERROR", "Ошибка валидации запроса", errors);
        }
    }

    private ResponseEntity<ErrorResponse> error(InboundErrorException e, String path) {
        ErrorResponse body = e.fieldErrors().isEmpty()
                ? ErrorResponse.of(e.status(), e.code(), e.getMessage(), path)
                : ErrorResponse.withFieldErrors(e.status(), e.code(), e.getMessage(), path, e.fieldErrors());
        return ResponseEntity.status(e.status()).body(body);
    }

    private ResponseEntity<ErrorResponse> internalError(String path) {
        return ResponseEntity.status(500)
                .body(ErrorResponse.of(500, "INTERNAL_ERROR", "Внутренняя ошибка сервера", path));
    }
}
