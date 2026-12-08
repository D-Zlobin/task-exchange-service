/**
 * Приём входящих результатов внешнего исполнения: общий обработчик callback
 * POST /api/integration/results, журнал received_results, актуальный
 * фактический результат и безопасный реестр входящих ошибок (main-db §3.9,
 * §3.10, §6.4, §7). Сверка подключается к тому же контуру в пакете 3C.
 */
package com.secreate.backend.integration.results;
