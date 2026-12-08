package com.secreate.emulator.management.release;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.callback.CallbackDeliveryExecutor;
import com.secreate.emulator.callback.CallbackDeliveryExecutor.AttemptOutcome;
import com.secreate.emulator.callback.PendingDeliveryResult;
import com.secreate.emulator.management.auth.OwnerAccount;
import com.secreate.emulator.management.auth.OwnerAccountRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Ручная доставка выбранных результатов владельцем.
 *
 * Команда валидируется целиком до доставки: неизвестный resultId отклоняет
 * запрос (422) без команды, попыток и расходования ключа. Команда, аудит
 * RESULTS_RELEASED и резерв Idempotency-Key фиксируются одной транзакцией,
 * затем попытки исполняются строго в порядке списка (дубли — отдельные
 * позиции), а каждая попытка журналируется общим исполнителем доставки.
 * Ключ завершается сохранённым ответом только когда все элементы доставлены;
 * при недоступности основного backend попытки сохраняются, ключ
 * освобождается, повтор с тем же ключом и телом выполняет команду заново.
 */
@Service
public class ReleaseResultsService {

    private static final String CODE_VALIDATION = "VALIDATION_ERROR";
    private static final String CODE_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT";
    private static final String CODE_DELIVERY_UNAVAILABLE = "UPSTREAM_UNAVAILABLE";
    private static final String CODE_CONFLICT = "CONFLICT";

    /** Ожидание завершения одновременно исполняемой команды с тем же ключом. */
    private static final long SAME_KEY_WAIT_MS = 15_000;
    private static final long SAME_KEY_POLL_MS = 100;

    private final OwnerAccountRepository ownerAccountRepository;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ReleaseJournal journal;
    private final CallbackDeliveryExecutor deliveryExecutor;

    public ReleaseResultsService(OwnerAccountRepository ownerAccountRepository,
                                 JdbcTemplate jdbcTemplate,
                                 ObjectMapper objectMapper,
                                 ReleaseJournal journal,
                                 CallbackDeliveryExecutor deliveryExecutor) {
        this.ownerAccountRepository = ownerAccountRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.journal = journal;
        this.deliveryExecutor = deliveryExecutor;
    }

    public ReleaseResultsResponse release(String idempotencyKey, ReleaseResultsRequest request, String ownerLogin) {
        OwnerAccount owner = ownerAccountRepository.findByLogin(ownerLogin)
                .orElseThrow(() -> new IllegalStateException("Сессия владельца без учётной записи: " + ownerLogin));
        List<UUID> orderedIds = List.copyOf(request.resultIds());
        String requestHash = ReleaseResultsSupport.sha256Hex(
                ReleaseResultsSupport.canonicalRequestJson(objectMapper, orderedIds));

        IdempotencyRecord existing = findKey(owner.id(), idempotencyKey);
        if (existing == null) {
            return executeNewCommand(owner, idempotencyKey, requestHash, orderedIds);
        }
        if (!existing.requestHash().equals(requestHash)) {
            throw new ReleaseException(409, CODE_IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key уже использован с другим телом запроса");
        }
        if (existing.inProgress()) {
            existing = awaitCompletion(existing.id());
        }
        return readSnapshot(existing.responseSnapshot());
    }

    private ReleaseResultsResponse executeNewCommand(OwnerAccount owner, String idempotencyKey, String requestHash,
                                                     List<UUID> orderedIds) {
        Map<UUID, PendingDeliveryResult> results = loadAll(orderedIds);
        String presetAtCommand = jdbcTemplate.queryForObject(
                "SELECT active_preset FROM scenario_state WHERE id = 1", String.class);

        ReleaseJournal.Claim claim;
        try {
            claim = journal.reserve(owner.id(), idempotencyKey, requestHash, orderedIds, presetAtCommand);
        } catch (DuplicateKeyException race) {
            // Одновременный повтор с тем же ключом зафиксировал команду первым:
            // дожидаемся её завершения и отвечаем по сохранённому результату.
            IdempotencyRecord raced = findKey(owner.id(), idempotencyKey);
            if (raced == null) {
                throw new ReleaseException(409, CODE_CONFLICT,
                        "Команда с этим Idempotency-Key уже выполняется; повторите запрос позже");
            }
            if (raced.inProgress()) {
                raced = awaitCompletion(raced.id());
            }
            return readSnapshot(raced.responseSnapshot());
        }

        List<ReleaseResultsResponse.Delivery> deliveries = new ArrayList<>();
        int failures = 0;
        for (int position = 0; position < orderedIds.size(); position++) {
            UUID resultId = orderedIds.get(position);
            AttemptOutcome outcome = deliveryExecutor.attempt(
                    claim.commandId(), position, results.get(resultId), false, presetAtCommand);
            if (outcome.delivered()) {
                // Единое UTC-представление в прямом ответе и в сохранённом
                // снапшоте ключа: повтор возвращает прежний результат побайтово.
                deliveries.add(new ReleaseResultsResponse.Delivery(
                        resultId, outcome.deliveredAt().withOffsetSameInstant(ZoneOffset.UTC)));
            } else {
                failures++;
            }
        }
        if (failures > 0) {
            journal.release(claim.claimId());
            throw new ReleaseException(502, CODE_DELIVERY_UNAVAILABLE,
                    "Основной backend недоступен: не доставлено " + failures + " из " + orderedIds.size()
                            + " результатов; команда сохранена, ключ не расходован");
        }
        ReleaseResultsResponse response = new ReleaseResultsResponse(deliveries);
        journal.complete(claim.claimId(), writeResponse(response));
        return response;
    }

    /**
     * Загрузка всех результатов команды: команда отклоняется целиком (422),
     * если хотя бы один resultId неизвестен; ключ не расходуется.
     */
    private Map<UUID, PendingDeliveryResult> loadAll(List<UUID> orderedIds) {
        String placeholders = orderedIds.stream().map(id -> "?").collect(Collectors.joining(", "));
        List<PendingDeliveryResult> rows = jdbcTemplate.query(
                CallbackDeliveryExecutor.DELIVERY_SELECT + " WHERE r.result_id IN (" + placeholders + ")",
                CallbackDeliveryExecutor.DELIVERY_ROW_MAPPER, orderedIds.toArray());
        Map<UUID, PendingDeliveryResult> byId = new LinkedHashMap<>();
        for (PendingDeliveryResult row : rows) {
            byId.put(row.resultId(), row);
        }
        List<UUID> missing = orderedIds.stream().filter(id -> !byId.containsKey(id)).distinct().toList();
        if (!missing.isEmpty()) {
            throw new ReleaseException(422, CODE_VALIDATION,
                    "Команда отклонена целиком: неизвестные resultId (" + missing.size() + ")",
                    missing.stream()
                            .map(id -> new ReleaseException.FieldViolation("resultIds", "Результат не найден: " + id))
                            .toList());
        }
        return byId;
    }

    private IdempotencyRecord findKey(long ownerAccountId, String key) {
        List<IdempotencyRecord> found = jdbcTemplate.query("""
                        SELECT id, request_hash, response_snapshot::text AS response_snapshot
                        FROM idempotency_key
                        WHERE endpoint = ? AND owner_account_id = ? AND key = ?
                        """,
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getLong("id"),
                        rs.getString("request_hash"),
                        rs.getString("response_snapshot")),
                ReleaseJournal.ENDPOINT_RESULT_RELEASE, ownerAccountId, key);
        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * Одновременный повтор того же ключа ждёт завершения исполняемой команды
     * и возвращает её сохранённый ответ; прерванная или ошибочная команда
     * даёт конфликт с честной диагностикой.
     */
    private IdempotencyRecord awaitCompletion(long claimId) {
        long deadline = System.currentTimeMillis() + SAME_KEY_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            List<String> snapshot = jdbcTemplate.query(
                    "SELECT response_snapshot::text AS response_snapshot FROM idempotency_key WHERE id = ?",
                    (rs, rowNum) -> rs.getString("response_snapshot"), claimId);
            if (snapshot.isEmpty()) {
                throw new ReleaseException(502, CODE_DELIVERY_UNAVAILABLE,
                        "Предыдущая команда с этим Idempotency-Key завершилась ошибкой доставки; "
                                + "повторите запрос");
            }
            if (!"null".equals(snapshot.get(0).trim())) {
                return new IdempotencyRecord(claimId, null, snapshot.get(0));
            }
            sleep(SAME_KEY_POLL_MS);
        }
        throw new ReleaseException(409, CODE_CONFLICT,
                "Команда с этим Idempotency-Key ещё выполняется; повторите запрос позже");
    }

    private ReleaseResultsResponse readSnapshot(String responseSnapshot) {
        try {
            return objectMapper.readValue(responseSnapshot, ReleaseResultsResponse.class);
        } catch (Exception exception) {
            throw new IllegalStateException("Сохранённый ответ команды release не читается", exception);
        }
    }

    private String writeResponse(ReleaseResultsResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (Exception exception) {
            throw new IllegalStateException("Ответ команды release не сериализуется", exception);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ReleaseException(409, CODE_CONFLICT, "Ожидание завершения команды прервано");
        }
    }

    private record IdempotencyRecord(long id, String requestHash, String responseSnapshot) {

        boolean inProgress() {
            return responseSnapshot != null && "null".equals(responseSnapshot.trim());
        }
    }
}
