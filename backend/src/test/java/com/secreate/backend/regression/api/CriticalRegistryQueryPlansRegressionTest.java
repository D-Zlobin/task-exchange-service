package com.secreate.backend.regression.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-02-15…16 — планы критичных запросов реестров на реальной PostgreSQL 16
 * с миграциями V1–V7 и представительными данными: запросы планировщика очереди,
 * отчёта фактического успеха, реестра инициатора и реестра входящих ошибок
 * обслуживаются существующими индексами. Проверяется форма плана
 * (enable_seqscan отключён принудительно), без нагрузочных заявлений и
 * порогов времени (docs/spec/05-performance.md — вне данного набора).
 */
class CriticalRegistryQueryPlansRegressionTest {

    private static final DataSource DATA_SOURCE = dataSource();
    private static final JdbcTemplate JDBC = new JdbcTemplate(DATA_SOURCE);

    static {
        Flyway.configure()
                .dataSource(RegressionApiTestBase.POSTGRES.getJdbcUrl(),
                        RegressionApiTestBase.POSTGRES.getUsername(),
                        RegressionApiTestBase.POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private static DataSource dataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(RegressionApiTestBase.POSTGRES.getJdbcUrl());
        dataSource.setUsername(RegressionApiTestBase.POSTGRES.getUsername());
        dataSource.setPassword(RegressionApiTestBase.POSTGRES.getPassword());
        return dataSource;
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!RegressionApiTestBase.POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }

    @BeforeEach
    void seedRepresentativeData() {
        JDBC.update("TRUNCATE TABLE tasks, creation_keys, delivery_queue, delivery_operations,"
                + " received_results, manual_closures, action_keys, task_history,"
                + " inbound_errors, inbound_error_attempts, reconciliation_runs, reconciliation_findings CASCADE");
        JDBC.update("DELETE FROM reconciliation_cursor");

        UUID initiator = JDBC.queryForObject(
                "SELECT id FROM users WHERE login = 'initiator'", UUID.class);
        Instant now = Instant.now();
        List<UUID> completedTasks = new ArrayList<>();

        String[] states = {"PENDING_SEND", "PENDING_SEND", "PENDING_SEND", "PENDING_SEND",
                "PENDING_SEND", "PENDING_SEND", "PENDING_SEND", "PENDING_SEND",
                "PENDING_RETRY", "PENDING_RETRY", "PENDING_RETRY", "PENDING_RETRY",
                "PENDING_RETRY", "PENDING_RETRY", "PENDING_RETRY", "PENDING_RETRY",
                "PENDING_RESULT", "PENDING_RESULT", "PENDING_RESULT", "PENDING_RESULT",
                "PENDING_RESULT", "PENDING_RESULT", "PENDING_RESULT", "PENDING_RESULT",
                "ACTION_REQUIRED", "ACTION_REQUIRED",
                "PROCESSING_COMPLETED", "PROCESSING_COMPLETED", "PROCESSING_COMPLETED", "PROCESSING_COMPLETED"};
        for (int i = 0; i < states.length; i++) {
            UUID taskId = UUID.randomUUID();
            Timestamp createdAt = Timestamp.from(now.minus(48 - i, ChronoUnit.HOURS));
            JDBC.update("INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at)"
                            + " VALUES (?, ?, ?, 'Сидированное задание регрессии', ?)",
                    taskId, initiator, "Реестровое задание " + i, createdAt);
            Timestamp nextAttempt = "PENDING_RETRY".equals(states[i])
                    ? Timestamp.from(now.minus(i, ChronoUnit.MINUTES)) : null;
            JDBC.update("INSERT INTO delivery_queue (business_task_id, exchange_state, next_attempt_at,"
                            + " attempt_count, updated_at) VALUES (?, ?, ?, ?, ?)",
                    taskId, states[i], nextAttempt, 1, createdAt);
            JDBC.update("INSERT INTO task_history (business_task_id, event_type, occurred_at, actor_kind, actor_id)"
                            + " VALUES (?, 'TASK_CREATED', ?, 'USER', ?)",
                    taskId, createdAt, initiator);
            if ("PROCESSING_COMPLETED".equals(states[i]) || "ACTION_REQUIRED".equals(states[i])) {
                completedTasks.add(taskId);
            }
        }

        // Актуальные фактические результаты: 4 успеха (в отчёте) и 2 ошибки исполнения.
        for (int i = 0; i < completedTasks.size(); i++) {
            UUID taskId = completedTasks.get(i);
            boolean success = i < 4;
            JDBC.update("INSERT INTO received_results (result_id, business_task_id, operation_id, result_origin,"
                            + " external_seq, outcome, payload, error_message, occurred_at, received_at, source)"
                            + " VALUES (?, ?, ?, 'EXECUTION', ?, ?, ?::jsonb, ?, ?, ?, 'CALLBACK')",
                    UUID.randomUUID(), taskId, UUID.randomUUID(), 100 + i,
                    success ? "SUCCESS" : "FAILURE",
                    success ? "{\"marker\":\"seed\"}" : null,
                    success ? null : "Исполнение завершилось ошибкой",
                    Timestamp.from(now.minus(20 - i, ChronoUnit.HOURS)),
                    Timestamp.from(now.minus(19 - i, ChronoUnit.HOURS)));
            Long receiptId = JDBC.queryForObject(
                    "SELECT id FROM received_results WHERE business_task_id = ? ORDER BY id DESC LIMIT 1",
                    Long.class, taskId);
            JDBC.update("UPDATE tasks SET latest_received_result_id = ? WHERE business_task_id = ?",
                    receiptId, taskId);
        }

        JDBC.update("INSERT INTO manual_closures (business_task_id, reason, reason_norm, closed_by, closed_at)"
                        + " VALUES (?, 'Сидированное закрытие', 'сидированное закрытие', ?, ?)",
                completedTasks.get(5), initiator, Timestamp.from(now.minus(1, ChronoUnit.HOURS)));

        for (int i = 0; i < 16; i++) {
            boolean open = i < 10;
            JDBC.update("INSERT INTO inbound_errors (public_id, received_at, business_task_id, operation_id,"
                            + " result_id, error_class, diagnostic, sanitized_payload, auth_passed, status,"
                            + " resolved_by, resolved_at, resolve_reason, resolve_reason_norm)"
                            + " VALUES (?, ?, ?, ?, ?, 'MALFORMED_PAYLOAD', 'Сидированная диагностика',"
                            + " '{\"seed\":true}', true, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), Timestamp.from(now.minus(i, ChronoUnit.HOURS)),
                    null, null, null, open ? "OPEN" : "RESOLVED",
                    open ? null : initiator,
                    open ? null : Timestamp.from(now.minus(i, ChronoUnit.HOURS)),
                    open ? null : "Сидированная причина",
                    open ? null : "сидированная причина");
        }
        JDBC.update("ANALYZE tasks");
        JDBC.update("ANALYZE delivery_queue");
        JDBC.update("ANALYZE received_results");
        JDBC.update("ANALYZE inbound_errors");
    }

    @Test
    void s06Wp060215_schedulerAndReportQueriesAreServedByExchangeIndexes() throws Exception {
        // Захват планировщика обслуживается индексами без последовательного сканирования
        // (на малом объёме планировщик может предпочесть PK частичным индексам состояний).
        String schedulerPlan = explain(
                "SELECT q.business_task_id, q.attempt_count, q.pending_trigger, q.pending_operator_id,"
                        + " t.title, t.description"
                        + " FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id"
                        + " WHERE q.exchange_state IN ('PENDING_SEND', 'PENDING_RETRY')"
                        + " AND (q.next_attempt_at IS NULL OR q.next_attempt_at <= now())"
                        + " AND NOT EXISTS (SELECT 1 FROM manual_closures mc"
                        + " WHERE mc.business_task_id = q.business_task_id)"
                        + " ORDER BY q.next_attempt_at ASC NULLS FIRST, q.business_task_id ASC"
                        + " LIMIT 1 FOR UPDATE OF q, t SKIP LOCKED");
        assertThat(schedulerPlan).doesNotContain("Seq Scan on delivery_queue");

        // Страница отчёта фактического успеха: соединение по актуальному результату без Seq Scan.
        String reportPlan = explain(
                "SELECT t.business_task_id, t.title, u.login AS initiator_login, lr.occurred_at,"
                        + " lr.received_at AS succeeded_at,"
                        + " (mc.business_task_id IS NOT NULL) AS manual_close_preceded"
                        + " FROM tasks t"
                        + " JOIN users u ON u.id = t.initiator_id"
                        + " JOIN received_results lr ON lr.id = t.latest_received_result_id"
                        + " AND lr.outcome = 'SUCCESS'"
                        + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id"
                        + " ORDER BY lr.received_at DESC, t.business_task_id DESC LIMIT 20");
        assertThat(reportPlan).doesNotContain("Seq Scan on received_results");

        // Счётчик фактического успеха dashboard — тот же критерий актуальности.
        String dashboardPlan = explain(
                "SELECT count(*) FROM tasks t"
                        + " JOIN received_results lr ON lr.id = t.latest_received_result_id"
                        + " AND lr.outcome = 'SUCCESS'"
                        + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id");
        assertThat(dashboardPlan).doesNotContain("Seq Scan on received_results");
    }

    @Test
    void s06Wp060216_initiatorAndInboundRegistryQueriesAreServedByIndexes() throws Exception {
        // Собственный реестр инициатора: фильтр по логину и хронологическая сортировка.
        String initiatorPlan = explain(
                "SELECT t.business_task_id, t.title, t.created_at"
                        + " FROM tasks t JOIN users u ON u.id = t.initiator_id"
                        + " WHERE u.login = 'initiator'"
                        + " ORDER BY t.created_at DESC, t.business_task_id DESC LIMIT 20");
        assertThat(initiatorPlan).doesNotContain("Seq Scan on tasks");

        // Общий технический реестр оператора с фильтром состояния обмена.
        String operatorPlan = explain(
                "SELECT t.business_task_id, t.title, t.created_at, q.exchange_state"
                        + " FROM tasks t"
                        + " JOIN users u ON u.id = t.initiator_id"
                        + " LEFT JOIN delivery_queue q ON q.business_task_id = t.business_task_id"
                        + " LEFT JOIN received_results lr ON lr.id = t.latest_received_result_id"
                        + " LEFT JOIN manual_closures mc ON mc.business_task_id = t.business_task_id"
                        + " WHERE q.exchange_state = 'ACTION_REQUIRED'"
                        + " ORDER BY t.created_at DESC, t.business_task_id DESC LIMIT 20");
        assertThat(operatorPlan).doesNotContain("Seq Scan on delivery_queue");

        // Открытые входящие ошибки: индекс (status, received_at) обслуживает фильтр и порядок.
        String inboundPlan = explain(
                "SELECT e.public_id, e.received_at, e.status, e.error_class"
                        + " FROM inbound_errors e WHERE e.status = 'OPEN'"
                        + " ORDER BY e.received_at DESC, e.id DESC LIMIT 20");
        assertThat(inboundPlan).contains("inbound_errors_status_received_at_idx");
        assertThat(inboundPlan).doesNotContain("Seq Scan on inbound_errors");
    }

    /** План запроса на отдельном соединении с принудительно отключённым Seq Scan. */
    private String explain(String sql) throws Exception {
        try (Connection connection = DATA_SOURCE.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SET enable_seqscan = off");
            List<String> lines = new ArrayList<>();
            try (var rs = statement.executeQuery("EXPLAIN " + sql)) {
                while (rs.next()) {
                    lines.add(rs.getString(1));
                }
            }
            statement.execute("SET enable_seqscan = on");
            return String.join("\n", lines);
        }
    }
}
