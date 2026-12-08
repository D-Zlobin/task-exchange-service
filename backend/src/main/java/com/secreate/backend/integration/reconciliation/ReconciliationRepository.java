package com.secreate.backend.integration.reconciliation;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Доступ к данным сверки: курсорный синглтон reconciliation_cursor, журнал
 * запусков reconciliation_runs и чтение расхождений reconciliation_findings.
 * Методы запуска вызываются внутри одной транзакции прогона (main-db §6.5):
 * блокировка строки курсора FOR UPDATE сериализует параллельные ручные и
 * автоматические запуски, курсор никогда не откатывается назад, а запись
 * запуска вставляется со статусом RUNNING и один раз дополняется итогом.
 * Запись FAILED создаётся отдельной транзакцией после отката неуспешного
 * прогона, поэтому выполнена отдельной вставкой с итоговым статусом.
 */
public class ReconciliationRepository {

    /** Строка расхождения для представления запуска. */
    public record FindingRow(String type, UUID businessTaskId, UUID resultId, String detail) {
    }

    /** Строка журнала запусков для read API. */
    public record RunRow(UUID runId, OffsetDateTime startedAt, OffsetDateTime finishedAt, String status,
                         long cursorBefore, long cursorAfter, Long newCursor, int fetchedCount,
                         int insertedCount, int duplicateCount, int findingCount) {

        /** Позиция последнего учтённого результата после запуска (контрактное поле cursor). */
        public long effectiveCursor() {
            return newCursor != null ? newCursor : cursorBefore;
        }
    }

    private static final short CURSOR_ROW_ID = 1;

    private final JdbcTemplate jdbc;

    public ReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Блокировка синглтона курсора до конца транзакции: второй запуск ждёт
     * завершения первого и читает уже продвинутый курсор (main-db §6.5).
     * Строка создаётся при первом запуске. lockTimeout ограничивает только
     * ожидание курсорной блокировки (ручной запуск); по истечении —
     * CursorLockTimeoutException. Нулевой/отрицательный таймаут — без ограничения.
     */
    public long lockCursor(Duration lockTimeout) {
        boolean bounded = lockTimeout != null && !lockTimeout.isZero() && !lockTimeout.isNegative();
        if (bounded) {
            jdbc.execute("SET LOCAL lock_timeout = " + lockTimeout.toMillis());
        }
        try {
            jdbc.update("INSERT INTO reconciliation_cursor (id, last_external_seq, updated_at)"
                    + " VALUES (?, 0, now()) ON CONFLICT (id) DO NOTHING", CURSOR_ROW_ID);
            Long cursor = jdbc.queryForObject(
                    "SELECT last_external_seq FROM reconciliation_cursor WHERE id = ? FOR UPDATE",
                    Long.class, CURSOR_ROW_ID);
            if (cursor == null) {
                throw new IllegalStateException("Строка курсора сверки недоступна после вставки");
            }
            if (bounded) {
                // Ограничение снимается только после успешного захвата: остальная
                // транзакция (блокировки заданий при обработке сообщений) не должна
                // обрываться по lock_timeout. При сбое захвата транзакция уже
                // отменена и будет откачена вызывающим кодом — сброс не нужен.
                jdbc.execute("SET LOCAL lock_timeout = 0");
            }
            return cursor;
        } catch (org.springframework.dao.DataAccessException e) {
            if (isLockTimeout(e)) {
                throw new CursorLockTimeoutException("Курсор сверки занят другим запуском", e);
            }
            throw e;
        }
    }

    private boolean isLockTimeout(org.springframework.dao.DataAccessException e) {
        if (e instanceof org.springframework.dao.PessimisticLockingFailureException) {
            return true;
        }
        Throwable current = e;
        while (current != null) {
            if (current instanceof org.postgresql.util.PSQLException psql
                    && "55P03".equals(psql.getSQLState())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Запись запуска в начале прогона (RUNNING); дополняется один раз при завершении. */
    public void insertRun(UUID runId, String mode, UUID operatorId, OffsetDateTime startedAt,
                          long cursorBefore) {
        jdbc.update("INSERT INTO reconciliation_runs (run_id, mode, operator_id, started_at, status,"
                        + " cursor_before, cursor_after, fetched_count, inserted_count, duplicate_count,"
                        + " finding_count) VALUES (?, ?, ?, ?, 'RUNNING', ?, ?, 0, 0, 0, 0)",
                runId, mode, operatorId, Timestamp.from(startedAt.toInstant()), cursorBefore, cursorBefore);
    }

    /** Итог успешного прогона: курсор продвинут, счётчики зафиксированы. */
    public void completeRun(UUID runId, OffsetDateTime finishedAt, long cursorAfter, long newCursor,
                            int fetchedCount, int insertedCount, int duplicateCount, int findingCount) {
        jdbc.update("UPDATE reconciliation_runs SET status = 'COMPLETED', finished_at = ?, cursor_after = ?,"
                        + " new_cursor = ?, fetched_count = ?, inserted_count = ?, duplicate_count = ?,"
                        + " finding_count = ?, error_message = NULL WHERE run_id = ?",
                Timestamp.from(finishedAt.toInstant()), cursorAfter, newCursor, fetchedCount,
                insertedCount, duplicateCount, findingCount, runId);
    }

    /**
     * Отдельная вставка FAILED-запуска после отката неуспешного прогона:
     * прогресс не применён (new_cursor = NULL, счётчики применения нулевые),
     * fetched_count отражает фактически прочитанное до сбоя. Причина — без
     * секретов и stack trace.
     */
    public void insertFailedRun(UUID runId, String mode, UUID operatorId, OffsetDateTime startedAt,
                                OffsetDateTime finishedAt, long cursorBefore, long cursorAfter,
                                int fetchedCount, String errorMessage) {
        jdbc.update("INSERT INTO reconciliation_runs (run_id, mode, operator_id, started_at, finished_at,"
                        + " status, cursor_before, cursor_after, new_cursor, fetched_count, inserted_count,"
                        + " duplicate_count, finding_count, error_message)"
                        + " VALUES (?, ?, ?, ?, ?, 'FAILED', ?, ?, NULL, ?, 0, 0, 0, ?)",
                runId, mode, operatorId, Timestamp.from(startedAt.toInstant()),
                Timestamp.from(finishedAt.toInstant()), cursorBefore, cursorAfter, fetchedCount, errorMessage);
    }

    /** Продвижение курсора победившим запуском; вызывается только внутри прогона под блокировкой. */
    public void advanceCursor(long newCursor, OffsetDateTime now) {
        jdbc.update("UPDATE reconciliation_cursor SET last_external_seq = ?, updated_at = ? WHERE id = ?",
                newCursor, Timestamp.from(now.toInstant()), CURSOR_ROW_ID);
    }

    /** Расхождения запуска в порядке фиксации. */
    public List<FindingRow> findingsForRun(UUID runId) {
        return jdbc.query("SELECT type, business_task_id, result_id, detail FROM reconciliation_findings"
                        + " WHERE run_id = ? ORDER BY id",
                (rs, rowNum) -> new FindingRow(
                        rs.getString("type"),
                        rs.getObject("business_task_id", UUID.class),
                        rs.getObject("result_id", UUID.class),
                        rs.getString("detail")),
                runId);
    }

    /** Текущая позиция курсора без блокировки (для представлений и проверок). */
    public Long currentCursor() {
        List<Long> values = jdbc.query("SELECT last_external_seq FROM reconciliation_cursor WHERE id = ?",
                (rs, rowNum) -> rs.getLong(1), CURSOR_ROW_ID);
        return values.isEmpty() ? null : values.get(0);
    }

    /** Страница журнала запусков; sortColumn — проверенная whitelist-колонка. */
    public List<RunRow> listRuns(int limit, int offset, String sortColumn, boolean ascending) {
        String direction = ascending ? "ASC" : "DESC";
        return jdbc.query("SELECT run_id, started_at, finished_at, status, cursor_before, cursor_after,"
                        + " new_cursor, fetched_count, inserted_count, duplicate_count, finding_count"
                        + " FROM reconciliation_runs ORDER BY " + sortColumn + " " + direction
                        + " NULLS LAST, run_id " + direction + " LIMIT ? OFFSET ?",
                (rs, rowNum) -> new RunRow(
                        rs.getObject("run_id", UUID.class),
                        rs.getObject("started_at", OffsetDateTime.class),
                        rs.getObject("finished_at", OffsetDateTime.class),
                        rs.getString("status"),
                        rs.getLong("cursor_before"),
                        rs.getLong("cursor_after"),
                        (Long) rs.getObject("new_cursor"),
                        rs.getInt("fetched_count"),
                        rs.getInt("inserted_count"),
                        rs.getInt("duplicate_count"),
                        rs.getInt("finding_count")),
                limit, offset);
    }

    public long countRuns() {
        Long total = jdbc.queryForObject("SELECT count(*) FROM reconciliation_runs", Long.class);
        return total == null ? 0 : total;
    }
}
