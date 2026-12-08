package com.secreate.backend.task.command;

import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.domain.TaskCommandService;
import com.secreate.backend.task.command.persistence.TaskCommandRepository;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Общее окружение command-проверок WP-02-02: один разделяемый PostgreSQL 16
 * на Testcontainers (singleton на JVM), полная цепочка Flyway-миграций
 * основной БД, сервис собирается на JdbcTemplate и менеджере транзакций
 * поверх контейнера без контекста приложения.
 */
public abstract class TaskCommandPostgresTestBase {

    static final PostgreSQLContainer<?> POSTGRES = startSharedPostgres();

    private static PostgreSQLContainer<?> startSharedPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        return container;
    }

    protected static DataSource dataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    protected static JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    protected static TaskCommandService service(DataSource dataSource) {
        JdbcTemplate jdbc = jdbcTemplate(dataSource);
        return new TaskCommandService(
                new DataSourceTransactionManager(dataSource),
                new TaskCommandRepository(jdbc),
                new TaskDetailsAssembler(jdbc));
    }

    protected static UUID insertUser(JdbcTemplate jdbc, String login) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, 'hash-for-tests', 'INITIATOR', ?, true, ?)",
                id, login, "Тестовый инициатор " + login, Timestamp.from(OffsetDateTime.now(ZoneOffset.UTC).toInstant()));
        return id;
    }

    protected static TaskCreateRequest request(String title, String description) {
        return new TaskCreateRequest(title, description, null, null);
    }

    protected static TaskCreateRequest request(String title, String description, UUID draftId, UUID correctedFromTaskId) {
        return new TaskCreateRequest(title, description, draftId, correctedFromTaskId);
    }

    protected static long countTasks(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject("SELECT count(*) FROM tasks WHERE business_task_id = ?",
                Long.class, businessTaskId);
    }

    protected static long countTasksByInitiator(JdbcTemplate jdbc, UUID initiatorId) {
        return jdbc.queryForObject("SELECT count(*) FROM tasks WHERE initiator_id = ?",
                Long.class, initiatorId);
    }

    protected static long countQueueEntriesByInitiator(JdbcTemplate jdbc, UUID initiatorId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id "
                        + "WHERE t.initiator_id = ?", Long.class, initiatorId);
    }

    protected static long countHistoryByInitiator(JdbcTemplate jdbc, UUID initiatorId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM task_history h JOIN tasks t ON t.business_task_id = h.business_task_id "
                        + "WHERE t.initiator_id = ?", Long.class, initiatorId);
    }

    protected static long countCreationKeys(JdbcTemplate jdbc, UUID initiatorId) {
        return jdbc.queryForObject("SELECT count(*) FROM creation_keys WHERE initiator_id = ?",
                Long.class, initiatorId);
    }

    protected static List<String> historyEventTypes(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForList("SELECT event_type FROM task_history WHERE business_task_id = ? ORDER BY id",
                String.class, businessTaskId);
    }

    protected record QueueState(String exchangeState, Integer attemptCount, OffsetDateTime nextAttemptAt) {
    }

    protected static QueueState queueState(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.queryForObject(
                "SELECT exchange_state, attempt_count, next_attempt_at FROM delivery_queue WHERE business_task_id = ?",
                (rs, rowNum) -> new QueueState(rs.getString("exchange_state"),
                        rs.getInt("attempt_count"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class)),
                businessTaskId);
    }

    protected static String historyCreatedDetail(JdbcTemplate jdbc, UUID businessTaskId) {
        return jdbc.query("SELECT detail::text FROM task_history WHERE business_task_id = ? AND event_type = 'TASK_CREATED'",
                rs -> rs.next() ? rs.getString(1) : null, businessTaskId);
    }

    @BeforeAll
    static void containerIsRunning() {
        if (!POSTGRES.isRunning()) {
            throw new IllegalStateException("Разделяемый контейнер PostgreSQL остановлен");
        }
    }
}
