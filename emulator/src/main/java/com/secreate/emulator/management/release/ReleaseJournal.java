package com.secreate.emulator.management.release;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Журнал команд ручной доставки: атомарное создание команды delivery_command,
 * записи аудита RESULTS_RELEASED и резервирование Idempotency-Key одной
 * транзакцией, а также завершение или освобождение ключа по итогам доставки.
 * Ключ резервируется до исполнения, чтобы одновременные повторы с тем же
 * ключом сериализовались, а расхождение тел отклонялось конфликтом.
 */
@Component
public class ReleaseJournal {

    static final String ENDPOINT_RESULT_RELEASE = "RESULT_RELEASE";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public ReleaseJournal(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Резервирование ключа и фиксация команды: delivery_command (MANUAL,
     * упорядоченный снапшот resultId, автор-владелец, снапшот пресета),
     * external_audit RESULTS_RELEASED с упорядоченным списком resultId и
     * idempotency_key с JSON-null снапшотом ответа (команда в исполнении).
     * Гонка двух одинаковых ключей разрешается откатом по уникальному
     * ограничению ключа.
     */
    @Transactional
    public Claim reserve(long ownerAccountId, String key, String requestHash, List<UUID> orderedResultIds,
                         String presetAtCommand) {
        long commandId = jdbcTemplate.query("""
                        INSERT INTO delivery_command (kind, ordered_result_ids, created_at,
                                                      created_by_owner_account_id, preset_at_command)
                        VALUES ('MANUAL', ?::jsonb, now(), ?, ?)
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                ReleaseResultsSupport.toOrderedIdsJson(objectMapper, orderedResultIds), ownerAccountId,
                presetAtCommand).get(0);
        jdbcTemplate.update("""
                        INSERT INTO external_audit (occurred_at, action, actor_kind, actor_owner_account_id,
                                                    preset_at_action, result_seq, delivery_command_id, details)
                        VALUES (now(), 'RESULTS_RELEASED', 'USER', ?, ?, NULL, ?, ?::jsonb)
                        """,
                ownerAccountId, presetAtCommand, commandId,
                auditDetailsJson(orderedResultIds));
        long claimId = jdbcTemplate.query("""
                        INSERT INTO idempotency_key (endpoint, key, owner_account_id, request_hash,
                                                     response_snapshot, created_result_seq, created_command_id,
                                                     created_at)
                        VALUES (?, ?, ?, ?, 'null'::jsonb, NULL, ?, now())
                        RETURNING id
                        """,
                (rs, rowNum) -> rs.getLong(1),
                ENDPOINT_RESULT_RELEASE, key, ownerAccountId, requestHash, commandId).get(0);
        return new Claim(claimId, commandId);
    }

    /** Завершение команды: сохранённый ответ для безопасного повтора ключа. */
    @Transactional
    public void complete(long claimId, String responseSnapshotJson) {
        jdbcTemplate.update("UPDATE idempotency_key SET response_snapshot = ?::jsonb WHERE id = ?",
                responseSnapshotJson, claimId);
    }

    /**
     * Освобождение ключа при неуспешной доставке: ключ не расходован,
     * владелец может повторить команду с тем же ключом и телом.
     */
    @Transactional
    public void release(long claimId) {
        jdbcTemplate.update("DELETE FROM idempotency_key WHERE id = ?", claimId);
    }

    private String auditDetailsJson(List<UUID> orderedResultIds) {
        ObjectNode details = objectMapper.createObjectNode();
        ArrayNode resultIds = details.putArray("resultIds");
        orderedResultIds.forEach(id -> resultIds.add(id.toString()));
        return details.toString();
    }

    /** Резерв ключа: идентификатор записи idempotency_key и созданной команды. */
    public record Claim(long claimId, long commandId) {
    }
}
