package com.secreate.backend.dashboard;

import com.secreate.backend.report.ActualSuccessQuery;
import com.secreate.backend.task.command.api.ErrorCode;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Сборка сводных показателей руководителя. Фактический успех запрашивается
 * только через общий контракт ActualSuccessQuery (реализация WP-04-02 по
 * tasks.latest_received_result_id); альтернативный критерий успеха здесь не
 * дублируется. Зависимость разрешается лениво через ObjectProvider: пока
 * реализация не сконфигурирована, endpoint отвечает явной ошибкой 500 вместо
 * выдуманного нулевого показателя.
 */
public class DashboardService {

    private final DashboardRepository repository;
    private final ObjectProvider<ActualSuccessQuery> actualSuccessQuery;

    public DashboardService(DashboardRepository repository,
                            ObjectProvider<ActualSuccessQuery> actualSuccessQuery) {
        this.repository = repository;
        this.actualSuccessQuery = actualSuccessQuery;
    }

    public Dashboard getDashboard() {
        ActualSuccessQuery successQuery = actualSuccessQuery.getIfAvailable();
        if (successQuery == null) {
            throw new DashboardException(500, ErrorCode.INTERNAL_ERROR,
                    "Источник показателя фактического успеха не сконфигурирован");
        }
        return new Dashboard(
                repository.countTotalTasks(),
                repository.countPendingTasks(),
                repository.countActionRequiredTasks(),
                repository.countManuallyClosedTasks(),
                successQuery.countActualSuccess(),
                repository.countExecutionErrorTasks());
    }
}
