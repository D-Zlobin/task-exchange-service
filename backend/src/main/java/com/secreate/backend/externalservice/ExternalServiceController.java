package com.secreate.backend.externalservice;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only прокси внешнего сервиса (основной OpenAPI, тег External service):
 * GET /api/external-service/state, /tasks, /tasks/{businessTaskId},
 * /operations, /executions, /results и /audit. Каждый запрос выполняет
 * реальный вызов технического read-only API эмулятора (/external-api/**,
 * WP-04-04) с сервисным секретом и возвращает его проекцию без изменений;
 * задокументированные фильтры, пагинация и сортировка пробрасываются по
 * whitelist каждого endpoint, идентификатор задания передаётся с
 * URI-кодированием. Контур не предоставляет ни одной изменяющей операции:
 * матрица SecurityConfig разрешает здесь только GET для OPERATOR и MANAGER,
 * любые POST/PUT/PATCH/DELETE отклоняются; управляющий /management/api/
 * владельца не проксируется. При сбое чтения отвечает 502
 * EXTERNAL_READ_ERROR с временем последней успешной попытки вместо пустого
 * журнала или устаревших данных.
 */
@RestController
@RequestMapping("/api/external-service")
public class ExternalServiceController {

    private static final List<String> TASKS_PARAMS = List.of("query", "status", "page", "size", "sort");
    private static final List<String> OPERATIONS_PARAMS = List.of("businessTaskId", "outcome", "page", "size", "sort");
    private static final List<String> EXECUTIONS_PARAMS = List.of("businessTaskId", "outcome", "page", "size", "sort");
    private static final List<String> RESULTS_PARAMS = List.of(
            "businessTaskId", "outcome", "source", "deliveryStatus", "page", "size", "sort");
    private static final List<String> AUDIT_PARAMS = List.of("action", "page", "size", "sort");

    private final ExternalServiceReadService service;

    public ExternalServiceController(ExternalServiceReadService service) {
        this.service = service;
    }

    @GetMapping(value = "/state", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> state() {
        return respond(service.read("/external-api/state", Map.of()));
    }

    @GetMapping(value = "/tasks", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> tasks(@RequestParam Map<String, String> params) {
        return respond(service.read("/external-api/tasks", whitelist(params, TASKS_PARAMS)));
    }

    @GetMapping(value = "/tasks/{businessTaskId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> task(@PathVariable("businessTaskId") String businessTaskId) {
        return respond(service.read("/external-api/tasks/{businessTaskId}", Map.of(), businessTaskId));
    }

    @GetMapping(value = "/operations", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> operations(@RequestParam Map<String, String> params) {
        return respond(service.read("/external-api/operations", whitelist(params, OPERATIONS_PARAMS)));
    }

    @GetMapping(value = "/executions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> executions(@RequestParam Map<String, String> params) {
        return respond(service.read("/external-api/executions", whitelist(params, EXECUTIONS_PARAMS)));
    }

    @GetMapping(value = "/results", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> results(@RequestParam Map<String, String> params) {
        return respond(service.read("/external-api/results/journal", whitelist(params, RESULTS_PARAMS)));
    }

    @GetMapping(value = "/audit", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> audit(@RequestParam Map<String, String> params) {
        return respond(service.read("/external-api/audit", whitelist(params, AUDIT_PARAMS)));
    }

    private ResponseEntity<String> respond(ExternalServiceReadService.ProxyResponse response) {
        return ResponseEntity.status(response.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response.body());
    }

    /** Пробрасывает только задокументированные параметры endpoint, сохраняя их значения. */
    private Map<String, String> whitelist(Map<String, String> params, List<String> allowed) {
        Map<String, String> forwarded = new LinkedHashMap<>();
        for (String name : allowed) {
            String value = params.get(name);
            if (value != null) {
                forwarded.put(name, value);
            }
        }
        return forwarded;
    }
}
