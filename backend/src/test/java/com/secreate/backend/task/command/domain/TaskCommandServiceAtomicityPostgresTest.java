package com.secreate.backend.task.command.domain;

import com.secreate.backend.task.command.TaskCommandPostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Атомарность создания: вставка задания, очереди, ключа и двух событий
 * истории — одна транзакция. Инжекция сбоя на записи истории откатывает
 * всё: ни задания, ни элемента очереди, ни ключа не остаётся.
 */
class TaskCommandServiceAtomicityPostgresTest extends TaskCommandPostgresTestBase {

    private final DataSource dataSource = dataSource();
    private final JdbcTemplate jdbc = jdbcTemplate(dataSource);

    private String login;
    private UUID initiatorId;

    @BeforeEach
    void createInitiator() {
        login = "atom-" + UUID.randomUUID();
        initiatorId = insertUser(jdbc, login);
    }

    @Test
    void injectedHistoryFailureRollsBackTaskQueueAndKey() {
        DataSource failing = new HistoryFailingDataSource(dataSource);
        JdbcTemplate failingJdbc = jdbcTemplate(failing);
        TaskCommandService failingService = service(failing);

        assertThatThrownBy(() -> failingService.createOrReplay(login, "key-failure", request("t", "d")))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("injected history failure");

        assertThat(countTasksByInitiator(jdbc, initiatorId)).isZero();
        assertThat(countCreationKeys(jdbc, initiatorId)).isZero();
        assertThat(countQueueEntriesByInitiator(jdbc, initiatorId)).isZero();
        assertThat(countHistoryByInitiator(jdbc, initiatorId)).isZero();
    }

    @Test
    void serviceWithoutFailureStillCommitsAtomically() {
        TaskCommandService workingService = service(dataSource);
        UUID businessTaskId = workingService.createOrReplay(login, "key-ok", request("t", "d"))
                .details().businessTaskId();

        assertThat(countTasks(jdbc, businessTaskId)).isEqualTo(1);
        assertThat(countCreationKeys(jdbc, initiatorId)).isEqualTo(1);
        assertThat(queueState(jdbc, businessTaskId).exchangeState()).isEqualTo("PENDING_SEND");
    }

    /**
     * DataSource-прокси: соединение проксируется, prepareStatement/createStatement
     * с INSERT INTO task_history завершаются SQLException.
     */
    private static final class HistoryFailingDataSource extends DelegatingDataSource {

        private HistoryFailingDataSource(DataSource targetDataSource) {
            super(targetDataSource);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(super.getConnection(username, password));
        }

        private Connection wrap(Connection target) {
            InvocationHandler handler = new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    if (args != null && args.length > 0 && args[0] instanceof String sql
                            && isStatementFactory(method.getName()) && isHistoryInsert(sql)) {
                        throw new SQLException("injected history failure");
                    }
                    return method.invoke(target, args);
                }
            };
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, handler);
        }

        private boolean isStatementFactory(String methodName) {
            return "prepareStatement".equals(methodName) || "createStatement".equals(methodName);
        }

        private boolean isHistoryInsert(String sql) {
            return sql.toLowerCase(Locale.ROOT).contains("insert into task_history");
        }
    }
}
