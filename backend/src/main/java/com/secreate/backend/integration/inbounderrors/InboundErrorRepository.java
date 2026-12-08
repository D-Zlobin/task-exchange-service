package com.secreate.backend.integration.inbounderrors;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Доступ к данным жизненного цикла входящих ошибок: реестр inbound_errors
 * (публичный public_id наружу, внутренний bigint — только в FK), append-only
 * журнал inbound_error_attempts и ключи действий action_keys для
 * INBOUND_ERROR_REPROCESS / INBOUND_ERROR_RESOLVE (main-db §3.7, §3.10–§3.11).
 * Изменяющие методы вызываются внутри транзакции действия под блокировкой
 * строки ошибки (SELECT ... FOR UPDATE OF e, main-db §6.6); журналы попыток и
 * ключей только пополняются — прав UPDATE/DELETE у них нет по миграции V3.
 */
public class InboundErrorRepository {

    private static final String CARD_SELECT = "SELECT e.id, e.public_id, e.received_at, e.business_task_id,"
            + " e.operation_id, e.result_id, e.error_class, e.diagnostic,"
            + " e.sanitized_payload::text AS sanitized_payload, e.auth_passed, e.status,"
            + " e.linked_business_task_id, e.resolved_at, e.resolve_reason, e.resolve_reason_norm,"
            + " ru.login AS resolved_by_login"
            + " FROM inbound_errors e LEFT JOIN users ru ON ru.id = e.resolved_by";

    private final JdbcTemplate jdbc;

    public InboundErrorRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Полная строка ошибки с логином автора разрешения (для карточки и блокировки). */
    public record ErrorRow(long id, UUID publicId, OffsetDateTime receivedAt, UUID businessTaskId,
                           UUID operationId, UUID resultId, String errorClass, String diagnostic,
                           String sanitizedPayload, boolean authPassed, String status,
                           UUID linkedBusinessTaskId, OffsetDateTime resolvedAt, String resolveReason,
                           String resolveReasonNorm, String resolvedByLogin) {
    }

    /** Попытка повторной обработки с логином оператора. */
    public record AttemptRow(int attemptNo, OffsetDateTime attemptedAt, String outcome,
                             String diagnostic, String actorLogin) {
    }

    /** Ранее применённый ключ действия с хэшем канонического тела. */
    public record ActionKeyRow(long id, String requestHash) {
    }

    /** Критерии реестра; значения enum-фильтров уже проверены сервисом. */
    public record RegistryCriteria(String status, String errorClass, UUID businessTaskId, String query,
                                   int page, int size) {
    }

    public record ListPage<T>(List<T> content, long totalElements) {
    }

    /**
     * Блокировка строки ошибки под действие (main-db §6.6): сериализует
     * reprocess/resolve одной записи между собой и с повторными кликами.
     * Блокируется только строка inbound_errors (FOR UPDATE OF e).
     */
    public Optional<ErrorRow> lockByPublicId(UUID publicId) {
        return jdbc.query(CARD_SELECT + " WHERE e.public_id = ? FOR UPDATE OF e",
                (rs, rowNum) -> mapRow(rs), publicId).stream().findFirst();
    }

    /** Чтение карточки без блокировки (GET и сборка ответа после действия). */
    public Optional<ErrorRow> findByPublicId(UUID publicId) {
        return jdbc.query(CARD_SELECT + " WHERE e.public_id = ?",
                (rs, rowNum) -> mapRow(rs), publicId).stream().findFirst();
    }

    /** Страница общего реестра, включая записи без business_task_id. */
    public ListPage<InboundErrorListItem> list(RegistryCriteria criteria, String orderColumn, boolean ascending) {
        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        appendFilter(where, args, "e.status = ?", criteria.status());
        appendFilter(where, args, "e.error_class = ?", criteria.errorClass());
        appendFilter(where, args, "e.business_task_id = ?", criteria.businessTaskId());
        if (criteria.query() != null) {
            String escaped = escapeLike(criteria.query().toLowerCase(java.util.Locale.ROOT));
            where.append(where.isEmpty() ? " WHERE " : " AND ")
                    .append("(lower(e.diagnostic) LIKE '%' || ? || '%' ESCAPE '\\'"
                            + " OR lower(e.business_task_id::text) LIKE '%' || ? || '%' ESCAPE '\\'"
                            + " OR lower(e.operation_id::text) LIKE '%' || ? || '%' ESCAPE '\\'"
                            + " OR lower(e.result_id::text) LIKE '%' || ? || '%' ESCAPE '\\')");
            args.add(escaped);
            args.add(escaped);
            args.add(escaped);
            args.add(escaped);
        }

        Long total = jdbc.queryForObject("SELECT count(*) FROM inbound_errors e" + where, Long.class,
                args.toArray());

        String direction = ascending ? "ASC" : "DESC";
        String sql = "SELECT e.public_id, e.received_at, e.status, e.error_class, e.business_task_id,"
                + " e.operation_id, e.result_id, e.diagnostic, e.auth_passed"
                + " FROM inbound_errors e" + where
                + " ORDER BY " + orderColumn + " " + direction + ", e.id " + direction
                + " LIMIT ? OFFSET ?";
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add((long) criteria.size());
        pageArgs.add((long) criteria.page() * criteria.size());
        List<InboundErrorListItem> content = jdbc.query(sql, (rs, rowNum) -> new InboundErrorListItem(
                rs.getObject("public_id", UUID.class),
                rs.getObject("received_at", OffsetDateTime.class),
                rs.getString("status"),
                rs.getString("error_class"),
                rs.getObject("business_task_id", UUID.class),
                rs.getObject("operation_id", UUID.class),
                rs.getObject("result_id", UUID.class),
                rs.getString("diagnostic"),
                rs.getBoolean("auth_passed") && "OPEN".equals(rs.getString("status"))),
                pageArgs.toArray());
        return new ListPage<>(content, total == null ? 0 : total);
    }

    /** История попыток повторной обработки в порядке номеров (append-only). */
    public List<AttemptRow> attempts(long inboundErrorId) {
        return jdbc.query("SELECT a.attempt_no, a.attempted_at, a.outcome, a.diagnostic, u.login AS actor_login"
                        + " FROM inbound_error_attempts a JOIN users u ON u.id = a.actor_id"
                        + " WHERE a.inbound_error_id = ? ORDER BY a.attempt_no",
                (rs, rowNum) -> new AttemptRow(
                        rs.getInt("attempt_no"),
                        rs.getObject("attempted_at", OffsetDateTime.class),
                        rs.getString("outcome"),
                        rs.getString("diagnostic"),
                        rs.getString("actor_login")),
                inboundErrorId);
    }

    public Optional<UUID> findUserIdByLogin(String login) {
        return jdbc.query("SELECT id FROM users WHERE login = ?",
                rs -> rs.next() ? Optional.of(rs.getObject("id", UUID.class)) : Optional.empty(), login);
    }

    /** Существование задания для предварительной проверки сохранённого сообщения. */
    public boolean taskExists(UUID businessTaskId) {
        Boolean found = jdbc.query(
                con -> {
                    var ps = con.prepareStatement("SELECT 1 FROM tasks WHERE business_task_id = ?");
                    ps.setObject(1, businessTaskId);
                    return ps;
                },
                (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) rs -> rs.next());
        return Boolean.TRUE.equals(found);
    }

    public Optional<ActionKeyRow> findActionKey(UUID actorId, String action, long subjectErrorId,
                                                String idempotencyKey) {
        return jdbc.query("SELECT id, request_hash FROM action_keys WHERE actor_id = ? AND action = ? "
                        + "AND subject_error_id = ? AND subject_task_id IS NULL AND idempotency_key = ?",
                rs -> rs.next()
                        ? Optional.of(new ActionKeyRow(rs.getLong("id"), rs.getString("request_hash")))
                        : Optional.empty(),
                actorId, action, subjectErrorId, idempotencyKey);
    }

    /** Вставка ключа действия с возвратом суррогатного id для ссылки попытки. */
    public long insertActionKey(UUID actorId, String action, long subjectErrorId, String idempotencyKey,
                                String requestHash, String resultRefJson, OffsetDateTime createdAt) {
        Long id = jdbc.queryForObject("INSERT INTO action_keys (actor_id, action, subject_task_id, "
                        + "subject_error_id, idempotency_key, request_hash, result_ref, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, ?, CAST(? AS jsonb), ?) RETURNING id",
                Long.class, actorId, action, subjectErrorId, idempotencyKey, requestHash, resultRefJson,
                Timestamp.from(createdAt.toInstant()));
        if (id == null) {
            throw new IllegalStateException("Ключ действия не был сохранён");
        }
        return id;
    }

    /** Append-only попытка повторной обработки; номер уникален в рамках ошибки (V3). */
    public void insertAttempt(long inboundErrorId, int attemptNo, OffsetDateTime attemptedAt, UUID actorId,
                              Long actionKeyId, String outcome, String diagnostic) {
        jdbc.update("INSERT INTO inbound_error_attempts (inbound_error_id, attempt_no, attempted_at, actor_id,"
                        + " action_key_id, outcome, diagnostic) VALUES (?, ?, ?, ?, ?, ?, ?)",
                inboundErrorId, attemptNo, Timestamp.from(attemptedAt.toInstant()), actorId, actionKeyId,
                outcome, diagnostic);
    }

    public int nextAttemptNo(long inboundErrorId) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(attempt_no), 0) FROM inbound_error_attempts WHERE inbound_error_id = ?",
                Integer.class, inboundErrorId);
        return (max == null ? 0 : max) + 1;
    }

    /**
     * Единственный переход OPEN → RESOLVED (main-db §3.10): автор, время,
     * причина с канонической формой и, для успешного reprocess, связь с
     * заданием. Вызывается под блокировкой строки; повторных переходов нет.
     */
    public void markResolved(long inboundErrorId, UUID resolvedBy, OffsetDateTime resolvedAt, String reason,
                             String reasonNorm, UUID linkedBusinessTaskId) {
        int updated = jdbc.update("UPDATE inbound_errors SET status = 'RESOLVED', resolved_by = ?,"
                        + " resolved_at = ?, resolve_reason = ?, resolve_reason_norm = ?,"
                        + " linked_business_task_id = COALESCE(?, linked_business_task_id)"
                        + " WHERE id = ? AND status = 'OPEN'",
                resolvedBy, Timestamp.from(resolvedAt.toInstant()), reason, reasonNorm,
                linkedBusinessTaskId, inboundErrorId);
        if (updated != 1) {
            throw new IllegalStateException("Переход OPEN -> RESOLVED не выполнен для ошибки " + inboundErrorId);
        }
    }

    private static ErrorRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ErrorRow(
                rs.getLong("id"),
                rs.getObject("public_id", UUID.class),
                rs.getObject("received_at", OffsetDateTime.class),
                rs.getObject("business_task_id", UUID.class),
                rs.getObject("operation_id", UUID.class),
                rs.getObject("result_id", UUID.class),
                rs.getString("error_class"),
                rs.getString("diagnostic"),
                rs.getString("sanitized_payload"),
                rs.getBoolean("auth_passed"),
                rs.getString("status"),
                rs.getObject("linked_business_task_id", UUID.class),
                rs.getObject("resolved_at", OffsetDateTime.class),
                rs.getString("resolve_reason"),
                rs.getString("resolve_reason_norm"),
                rs.getString("resolved_by_login"));
    }

    private static void appendFilter(StringBuilder where, List<Object> args, String condition, Object value) {
        if (value == null) {
            return;
        }
        where.append(where.isEmpty() ? " WHERE " : " AND ").append(condition);
        args.add(value);
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
