package com.secreate.emulator.api.readonly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.management.read.ReadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Read-only чтение внешнего аудита для технического контура /external-api/.
 * Только SELECT по external_audit: журнал не изменяется, авторство не
 * подменяется — actor берётся из записи аудита (логин владельца для USER,
 * «SYSTEM» для автоматических доставок). Ссылки на результаты восстанавливаются
 * из самих журналов: исправленный результат — по result_seq записи аудита,
 * ручная доставка — по упорядоченному снапшоту команды delivery_command,
 * автоматическая доставка — по result_seq, а для записей до V4 — по resultSeq
 * из details. Ошибки чтения БД пробрасываются вызывающему
 * коду и не подменяются пустыми страницами.
 */
@Service
@Transactional(readOnly = true)
public class ExternalAuditReadService {

    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private static final String SORT_ASC = "ASC";
    private static final String SORT_DESC = "DESC";
    private static final String SYSTEM_ACTOR = "SYSTEM";
    private static final String ACTION_RESULTS_RELEASED = "RESULTS_RELEASED";

    private static final Set<String> AUDIT_ACTIONS = Set.of(
            "SCENARIO_CHANGED", "CORRECTED_RESULT_CREATED", "RESULTS_RELEASED", "RESULT_DELIVERED");

    /** Контрактные поля сортировки аудита (первое — по умолчанию). */
    private static final Map<String, String> AUDIT_SORT_COLUMNS = new LinkedHashMap<>();

    static {
        AUDIT_SORT_COLUMNS.put("occurredAt", "a.occurred_at");
        AUDIT_SORT_COLUMNS.put("auditId", "a.id");
        AUDIT_SORT_COLUMNS.put("actor", "COALESCE(oa.login, 'SYSTEM')");
    }

    private static final String FROM = """
            FROM external_audit a
            LEFT JOIN owner_account oa ON oa.id = a.actor_owner_account_id
            LEFT JOIN result linked
                ON linked.seq = COALESCE(a.result_seq, NULLIF(a.details ->> 'resultSeq', '')::bigint)
            LEFT JOIN delivery_command dc ON dc.id = a.delivery_command_id
            """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ExternalAuditReadService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Страница внешнего аудита: фильтр по типу действия, zero-based пагинация
     * и сортировка по контракту (occurredAt, auditId, actor).
     */
    public ExternalAuditPage audit(String action, Integer page, Integer size, String sort) {
        PageSpec pageSpec = pageSpec(page, size);
        SortSpec sortSpec = sortSpec(sort);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            String value = action.trim();
            if (!AUDIT_ACTIONS.contains(value)) {
                throw new ReadRequestException("action", "Недопустимый тип действия аудита: " + value);
            }
            where.append(" AND a.action = ?");
            params.add(value);
        }
        Long total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_audit a" + where, Long.class, params.toArray());
        long totalElements = total == null ? 0 : total;
        List<AuditEntry> content = jdbcTemplate.query("""
                        SELECT a.id AS audit_id, a.occurred_at, COALESCE(oa.login, 'SYSTEM') AS actor,
                               a.actor_kind, a.action, a.preset_to AS scenario,
                               linked.result_id AS single_result_id, dc.ordered_result_ids
                        """ + FROM + where
                        + " ORDER BY " + sortSpec.column() + " " + sortSpec.direction()
                        + ", a.id " + sortSpec.direction() + " LIMIT ? OFFSET ?",
                auditRow(), append(params, pageSpec.size(), pageSpec.offset()));
        return ExternalAuditPage.of(content, pageSpec.page(), pageSpec.size(), totalElements);
    }

    private RowMapper<AuditEntry> auditRow() {
        return (rs, rowNum) -> {
            String action = rs.getString("action");
            return new AuditEntry(
                    rs.getLong("audit_id"),
                    rs.getObject("occurred_at", OffsetDateTime.class),
                    rs.getString("actor"),
                    rs.getString("actor_kind"),
                    action,
                    rs.getString("scenario"),
                    resultIds(action, (UUID) rs.getObject("single_result_id"),
                            rs.getString("ordered_result_ids")));
        };
    }

    /**
     * Ссылки на результаты действия: ручная доставка — упорядоченный список
     * команды (с намеренными дублями); создание исправленного результата и
     * автоматическая доставка — один результат; смена пресета результатов не
     * имеет.
     */
    private List<UUID> resultIds(String action, UUID singleResultId, String orderedResultIdsJson) {
        if (ACTION_RESULTS_RELEASED.equals(action) && orderedResultIdsJson != null) {
            List<UUID> ordered = new ArrayList<>();
            try {
                for (JsonNode node : objectMapper.readTree(orderedResultIdsJson)) {
                    ordered.add(UUID.fromString(node.asText()));
                }
            } catch (Exception exception) {
                throw new IllegalStateException("Не удалось прочитать снапшот команды доставки аудита", exception);
            }
            return ordered;
        }
        return singleResultId == null ? null : List.of(singleResultId);
    }

    private static PageSpec pageSpec(Integer page, Integer size) {
        int pageValue = page == null ? DEFAULT_PAGE : page;
        int sizeValue = size == null ? DEFAULT_SIZE : size;
        if (pageValue < 0) {
            throw new ReadRequestException("page", "Номер страницы не может быть отрицательным");
        }
        if (sizeValue < 1 || sizeValue > MAX_SIZE) {
            throw new ReadRequestException("size", "Размер страницы должен быть от 1 до " + MAX_SIZE);
        }
        return new PageSpec(pageValue, sizeValue, (long) pageValue * sizeValue);
    }

    private static SortSpec sortSpec(String sort) {
        String raw = sort == null || sort.isBlank()
                ? AUDIT_SORT_COLUMNS.keySet().iterator().next()
                : sort.trim();
        String[] parts = raw.split(",", -1);
        if (parts.length > 2) {
            throw new ReadRequestException("sort", "Формат сортировки: field[,asc|desc]");
        }
        String column = AUDIT_SORT_COLUMNS.get(parts[0].trim());
        if (column == null) {
            throw new ReadRequestException("sort", "Недопустимое поле сортировки: " + parts[0].trim());
        }
        String direction = SORT_DESC;
        if (parts.length == 2) {
            if (SORT_ASC.equalsIgnoreCase(parts[1].trim())) {
                direction = SORT_ASC;
            } else if (!SORT_DESC.equalsIgnoreCase(parts[1].trim())) {
                throw new ReadRequestException("sort", "Направление сортировки должно быть asc или desc");
            }
        }
        return new SortSpec(column, direction);
    }

    private static Object[] append(List<Object> params, int size, long offset) {
        List<Object> all = new ArrayList<>(params);
        all.add(size);
        all.add(offset);
        return all.toArray();
    }

    private record PageSpec(int page, int size, long offset) {
    }

    private record SortSpec(String column, String direction) {
    }
}
