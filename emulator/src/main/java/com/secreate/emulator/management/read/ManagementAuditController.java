package com.secreate.emulator.management.read;

import com.secreate.emulator.api.readonly.ExternalAuditPage;
import com.secreate.emulator.api.readonly.ExternalAuditReadService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only внешний аудит действий владельца для консоли:
 * GET /management/api/audit (WP-04-10). Доступ — только с серверной сессией
 * владельца (ROLE_OWNER), см. OwnerSecurityConfig. Чтение делегируется общему
 * сервису аудита (тот же журнал external_audit, что видит технический
 * read-only контур): автор, время, пресет и ссылки на созданные или
 * доставленные результаты; фильтр по типу действия, zero-based пагинация и
 * контрактные сортировки. Журнал только пополняется — изменяющих операций на
 * этом пути нет.
 */
@RestController
@RequestMapping("/management/api")
public class ManagementAuditController {

    private final ExternalAuditReadService auditReadService;

    public ManagementAuditController(ExternalAuditReadService auditReadService) {
        this.auditReadService = auditReadService;
    }

    @GetMapping("/audit")
    public ExternalAuditPage audit(@RequestParam(required = false) String action,
                                   @RequestParam(required = false) Integer page,
                                   @RequestParam(required = false) Integer size,
                                   @RequestParam(required = false) String sort) {
        return auditReadService.audit(action, page, size, sort);
    }
}