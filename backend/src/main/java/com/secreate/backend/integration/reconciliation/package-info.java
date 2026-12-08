/**
 * Периодическая и ручная сверка результатов с внешним журналом эмулятора
 * (WP-03-09): курсорная выборка GET /external-api/results по монотонному
 * external_seq, обработка каждого сообщения общим сервисом
 * {@link com.secreate.backend.integration.results.ResultProcessingService}
 * (source = RECONCILIATION), журнал запусков reconciliation_runs, курсорный
 * синглтон reconciliation_cursor, сериализующий параллельные запуски блокировкой
 * строки PostgreSQL, и расхождения reconciliation_findings (main-db §3.12–§3.14,
 * §6.5; контракт эмулятора — ReconciliationResultsResponse).
 */
package com.secreate.backend.integration.reconciliation;
