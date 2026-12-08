package com.secreate.emulator.management.read;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only управляющий API консоли владельца: сводка эмулятора, реестр
 * внешних заданий, карточка задания и журналы операций, исполнений и
 * исходящих результатов с попытками доставки. Доступ — только с серверной
 * сессией владельца (ROLE_OWNER), см. OwnerSecurityConfig. Контур не изменяет
 * журналы и счётчики и не возвращает внутренние состояния основного
 * приложения.
 */
@RestController
@RequestMapping("/management/api")
public class ManagementReadController {

    private final ManagementReadService readService;

    public ManagementReadController(ManagementReadService readService) {
        this.readService = readService;
    }

    @GetMapping("/state")
    public EmulatorStateView state() {
        return readService.state();
    }

    @GetMapping("/tasks")
    public ExternalTasksPage tasks(@RequestParam(required = false) String query,
                                   @RequestParam(required = false) String status,
                                   @RequestParam(required = false) Integer page,
                                   @RequestParam(required = false) Integer size,
                                   @RequestParam(required = false) String sort) {
        return readService.tasks(query, status, page, size, sort);
    }

    @GetMapping("/tasks/{businessTaskId}")
    public ExternalTaskDetail task(@PathVariable String businessTaskId) {
        return readService.taskDetail(businessTaskId);
    }

    @GetMapping("/operations")
    public ExternalOperationsPage operations(@RequestParam(required = false) String businessTaskId,
                                             @RequestParam(required = false) String outcome,
                                             @RequestParam(required = false) Integer page,
                                             @RequestParam(required = false) Integer size,
                                             @RequestParam(required = false) String sort) {
        return readService.operations(businessTaskId, outcome, page, size, sort);
    }

    @GetMapping("/executions")
    public ExternalExecutionsPage executions(@RequestParam(required = false) String businessTaskId,
                                             @RequestParam(required = false) String outcome,
                                             @RequestParam(required = false) Integer page,
                                             @RequestParam(required = false) Integer size,
                                             @RequestParam(required = false) String sort) {
        return readService.executions(businessTaskId, outcome, page, size, sort);
    }

    @GetMapping("/results")
    public ExternalResultsPage results(@RequestParam(required = false) String businessTaskId,
                                       @RequestParam(required = false) String outcome,
                                       @RequestParam(required = false) String source,
                                       @RequestParam(required = false) String deliveryStatus,
                                       @RequestParam(required = false) Integer page,
                                       @RequestParam(required = false) Integer size,
                                       @RequestParam(required = false) String sort) {
        return readService.results(businessTaskId, outcome, source, deliveryStatus, page, size, sort);
    }
}
