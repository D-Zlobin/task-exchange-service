package com.secreate.backend.dashboard;

/**
 * Сводные показатели руководителя (OpenAPI Dashboard, GET /api/dashboard).
 * Категории не обязаны быть взаимоисключающими: поздний фактический успех
 * после ручного закрытия учитывается и в manuallyClosedTasks, и в
 * succeededTasks, а закрытое без успеха задание остаётся в manuallyClosedTasks.
 */
public record Dashboard(
        long totalTasks,
        long pendingTasks,
        long actionRequiredTasks,
        long manuallyClosedTasks,
        long succeededTasks,
        long executionErrorTasks) {
}
