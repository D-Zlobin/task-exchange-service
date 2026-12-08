package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.management.auth.OwnerAccount;
import com.secreate.emulator.management.auth.OwnerAccountRepository;
import com.secreate.emulator.management.correctedresult.CorrectedResultException.FieldViolation;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Создание исправленного результата владельцем
 * (POST /management/api/tasks/{businessTaskId}/results, WP-04-10).
 *
 * Тело разбирается и валидируется до расходования ключа
 * ({@link CreateCorrectedResultRequestParser}). Ключ идемпотентности привязан
 * к владельцу и каноническому хэшу тела: повтор с тем же телом возвращает
 * сохранённый ответ без второй записи результата, аудита и ключа; тот же ключ
 * с другим телом — конфликт 409. Создание выполняется одной транзакцией
 * журнала, поэтому одновременный повтор того же ключа сериализуется уникальным
 * ограничением и отвечает сохранённым результатом победившей команды.
 */
@Service
public class CorrectedResultService {

    private static final String CODE_VALIDATION = "VALIDATION_ERROR";
    private static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    private static final String CODE_CONFLICT = "CONFLICT";

    private final OwnerAccountRepository ownerAccountRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final CorrectedResultJournal journal;

    public CorrectedResultService(OwnerAccountRepository ownerAccountRepository,
                                  JdbcTemplate jdbcTemplate,
                                  ObjectMapper objectMapper,
                                  CorrectedResultJournal journal) {
        this.ownerAccountRepository = ownerAccountRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.journal = journal;
    }

    public CreatedResultView create(String idempotencyKey, String businessTaskIdRaw, JsonNode body,
                                    String ownerLogin) {
        UUID businessTaskId = requireUuid(businessTaskIdRaw);
        CreateCorrectedResultRequest request = CreateCorrectedResultRequestParser.parse(body);
        OffsetDateTime occurredAtUtc = CorrectedResultSupport.toUtc(request.occurredAt());
        String payloadJson = request.payload() == null ? null : request.payload().toString();
        OwnerAccount owner = ownerAccountRepository.findByLogin(ownerLogin)
                .orElseThrow(() -> new IllegalStateException("Сессия владельца без учётной записи: " + ownerLogin));
        String requestHash = CorrectedResultSupport.sha256Hex(CorrectedResultSupport.canonicalRequestJson(
                objectMapper, businessTaskId, request.outcome(), request.payload(), request.errorMessage(),
                occurredAtUtc));

        IdempotencyRecord existing = findKey(owner.id(), idempotencyKey);
        if (existing != null) {
            return replay(existing, requestHash);
        }
        try {
            return journal.create(owner, idempotencyKey, requestHash, businessTaskId,
                    request.outcome(), payloadJson, request.errorMessage(), occurredAtUtc);
        } catch (DuplicateKeyException race) {
            // Одновременный повтор с тем же ключом зафиксировал результат первым:
            // его транзакция уже содержит и запись, и снапшот ответа.
            IdempotencyRecord raced = findKey(owner.id(), idempotencyKey);
            if (raced == null) {
                throw new CorrectedResultException(409, CODE_CONFLICT,
                        "Команда с этим Idempotency-Key уже выполняется; повторите запрос позже");
            }
            return replay(raced, requestHash);
        }
    }

    private CreatedResultView replay(IdempotencyRecord record, String requestHash) {
        if (!record.requestHash().equals(requestHash)) {
            throw new CorrectedResultException(409, CODE_IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key уже использован с другим телом запроса");
        }
        try {
            return objectMapper.readValue(record.responseSnapshot(), CreatedResultView.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Сохранённый ответ создания результата не читается", exception);
        }
    }

    private IdempotencyRecord findKey(long ownerAccountId, String key) {
        List<IdempotencyRecord> found = jdbcTemplate.query("""
                        SELECT request_hash, response_snapshot::text AS response_snapshot
                        FROM idempotency_key
                        WHERE endpoint = ? AND owner_account_id = ? AND key = ?
                        """,
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getString("request_hash"),
                        rs.getString("response_snapshot")),
                CorrectedResultJournal.ENDPOINT_RESULT_CREATE, ownerAccountId, key);
        return found.isEmpty() ? null : found.get(0);
    }

    private UUID requireUuid(String raw) {
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new CorrectedResultException(400, CODE_VALIDATION, "Поля запроса не прошли проверку",
                    List.of(new FieldViolation("businessTaskId", "Значение должно быть UUID")));
        }
    }

    private record IdempotencyRecord(String requestHash, String responseSnapshot) {
    }
}