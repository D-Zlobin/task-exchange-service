package com.secreate.backend.dashboard;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Счётчики сводной панели из основной БД: только SELECT, состояние не
 * изменяется. Категории повторяют projections read API заданий
 * (TaskQueryRepository): ожидание — состояния очереди PENDING_SEND,
 * PENDING_RETRY и PENDING_RESULT; требование действия — ACTION_REQUIRED;
 * закрытие оператором — сохранённые записи manual_closures; ошибка
 * исполнения — актуальный результат tasks.latest_received_result_id с
 * исходом FAILURE. Фактический успех здесь не вычисляется: он приходит из
 * общего контракта report/ActualSuccessQuery.
 */
public class DashboardRepository {

    private final JdbcTemplate jdbc;

    public DashboardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long countTotalTasks() {
        return count("SELECT count(*) FROM tasks");
    }

    public long countPendingTasks() {
        return count("SELECT count(*) FROM delivery_queue q"
                + " JOIN tasks t ON t.business_task_id = q.business_task_id"
                + " WHERE q.exchange_state IN ('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT')");
    }

    public long countActionRequiredTasks() {
        return count("SELECT count(*) FROM delivery_queue q"
                + " JOIN tasks t ON t.business_task_id = q.business_task_id"
                + " WHERE q.exchange_state = 'ACTION_REQUIRED'");
    }

    public long countManuallyClosedTasks() {
        return count("SELECT count(*) FROM manual_closures mc"
                + " JOIN tasks t ON t.business_task_id = mc.business_task_id");
    }

    public long countExecutionErrorTasks() {
        return count("SELECT count(*) FROM tasks t"
                + " JOIN received_results lr ON lr.id = t.latest_received_result_id"
                + " WHERE lr.outcome = 'FAILURE'");
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0 : value;
    }
}
