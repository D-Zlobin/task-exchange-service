package com.secreate.emulator.api.readonly;

import com.secreate.emulator.management.read.EmulatorStateView;
import com.secreate.emulator.management.read.ExternalExecutionsPage;
import com.secreate.emulator.management.read.ExternalOperationsPage;
import com.secreate.emulator.management.read.ExternalResultsPage;
import com.secreate.emulator.management.read.ExternalTaskDetail;
import com.secreate.emulator.management.read.ExternalTasksPage;
import com.secreate.emulator.management.read.ManagementReadService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Технический read-only API эмулятора для основного backend (WP-04-04,
 * контур /external-api/). Отдаёт состояние, реестр внешних заданий, карточку
 * задания, журналы операций, исполнений, результатов с попытками доставки и
 * внешний аудит — те же проекции реальной БД эмулятора, что и консоль
 * владельца, но через сервисную аутентификацию X-Service-Token
 * (ExternalApiSecurityConfig), а не через сессию владельца. Контур не
 * предоставляет ни одной изменяющей операции: управление пресетами,
 * созданием и доставкой результатов остаётся только в /management/api/.
 * Чтение не зависит от основного backend и его БД.
 */
@RestController
@RequestMapping("/external-api")
public class ExternalReadOnlyController {

    private final ManagementReadService readService;
    private final ExternalAuditReadService auditReadService;

    public ExternalReadOnlyController(ManagementReadService readService,
                                      ExternalAuditReadService auditReadService) {
        this.readService = readService;
        this.auditReadService = auditReadService;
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

    @GetMapping("/results/journal")
    public ExternalResultsPage resultsJournal(@RequestParam(required = false) String businessTaskId,
                                              @RequestParam(required = false) String outcome,
                                              @RequestParam(required = false) String source,
                                              @RequestParam(required = false) String deliveryStatus,
                                              @RequestParam(required = false) Integer page,
                                              @RequestParam(required = false) Integer size,
                                              @RequestParam(required = false) String sort) {
        return readService.results(businessTaskId, outcome, source, deliveryStatus, page, size, sort);
    }

    @GetMapping("/audit")
    public ExternalAuditPage audit(@RequestParam(required = false) String action,
                                   @RequestParam(required = false) Integer page,
                                   @RequestParam(required = false) Integer size,
                                   @RequestParam(required = false) String sort) {
        return auditReadService.audit(action, page, size, sort);
    }
}
