package com.secreate.backend.integration.inbounderrors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.integration.inbounderrors.InboundErrorRepository.AttemptRow;
import com.secreate.backend.integration.inbounderrors.InboundErrorRepository.ErrorRow;
import com.secreate.backend.integration.inbounderrors.InboundErrorRepository.RegistryCriteria;
import com.secreate.backend.integration.results.ResultMessage;
import com.secreate.backend.integration.results.ResultMessageValidator;
import com.secreate.backend.integration.results.ResultProcessingService;
import com.secreate.backend.security.api.ApiFieldError;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Жизненный цикл входящих ошибок (WP-04-01, main-db §3.10–§3.11, §6.6):
 * общий реестр с фильтрами и whitelist-сортировкой, карточка с историей
 * обработки, повторная обработка сохранённого сообщения и ручное разрешение.
 *
 * Reprocess работает в одной транзакции действия: блокировка строки ошибки
 * сериализует гонки, ключ идемпотентности защищает от двойного клика, само
 * сообщение обрабатывает общий обработчик результатов (ResultProcessingService
 * присоединяется к транзакции), поэтому успешный reprocess атомарно вставляет
 * получение по правилам §6.4, закрывает ошибку, связывает её с заданием и
 * добавляет попытку SUCCESS. Ожидаемые отказы (сообщение не прошло валидацию,
 * задание неизвестно) фиксируются попыткой FAILED в той же транзакции без
 * изменения бизнес-состояния; неожиданный сбой откатывает обработку целиком,
 * а попытка FAILED с тем же ключом записывается отдельной транзакцией.
 * Неаутентифицированное сообщение (auth_passed = false) не обрабатывается
 * никогда — только просмотр и ручное разрешение с причиной.
 *
 * Resolve выполняет единственный переход OPEN → RESOLVED с обязательной
 * причиной: повтор с той же канонической причиной не создаёт событие, другая
 * причина после разрешения — 409. Повтор действия с тем же Idempotency-Key
 * возвращает текущую карточку без второго изменения (как retry/manual-close);
 * тот же ключ с другим телом — 409 IDEMPOTENCY_CONFLICT.
 */
public class InboundErrorService {

    /** Служебная причина автоматического закрытия после успешного reprocess (main-db §3.10). */
    static final String REPROCESS_RESOLVE_REASON =
            "Ошибка закрыта автоматически после успешной повторной обработки сообщения";

    private static final String ACTION_REPROCESS = "INBOUND_ERROR_REPROCESS";
    private static final String ACTION_RESOLVE = "INBOUND_ERROR_RESOLVE";
    private static final String RESULT_REF_FAILED = "{\"attemptOutcome\":\"FAILED\"}";
    private static final String RESULT_REF_RESOLVED = "{\"status\":\"RESOLVED\"}";

    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final int MAX_QUERY_LENGTH = 255;
    private static final int MAX_DIAGNOSTIC_LENGTH = 4000;

    /** Whitelist сортировки реестра: контрактное поле → колонка (хронология получения). */
    private static final Map<String, String> SORT_COLUMNS = new LinkedHashMap<>();

    static {
        SORT_COLUMNS.put("receivedAt", "e.received_at");
        SORT_COLUMNS.put("createdAt", "e.received_at");
    }

    private final TransactionTemplate transaction;
    private final InboundErrorRepository repository;
    private final ResultProcessingService processingService;
    private final ResultMessageValidator validator = new ResultMessageValidator();
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();

    public InboundErrorService(PlatformTransactionManager transactionManager,
                               InboundErrorRepository repository,
                               ResultProcessingService processingService,
                               Clock clock) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.processingService = processingService;
        this.clock = clock;
    }

    /** Общий реестр входящих ошибок, включая записи без business_task_id. */
    public InboundErrorPage list(Map<String, String> params) {
        List<ApiFieldError> errors = new ArrayList<>();
        int page = parsePage(params, errors);
        int size = parseSize(params, errors);
        SortRequest sort = parseSort(params, errors);
        String status = enumParam(params, "status", List.of("OPEN", "RESOLVED"), errors);
        String errorClass = enumParam(params, "errorClass",
                List.of("MALFORMED_PAYLOAD", "UNKNOWN_BUSINESS_TASK", "TEMPORARILY_UNPROCESSABLE",
                        "UNAUTHENTICATED"), errors);
        UUID businessTaskId = uuidParam(params, "businessTaskId", errors);
        String query = stringParam(params, "query", MAX_QUERY_LENGTH, errors);
        if (!errors.isEmpty()) {
            throw new InboundErrorException(400, "VALIDATION_ERROR", "Ошибка валидации запроса", errors);
        }
        InboundErrorRepository.ListPage<InboundErrorListItem> result = repository.list(
                new RegistryCriteria(status, errorClass, businessTaskId, query, page, size),
                sort.column(), sort.ascending());
        return new InboundErrorPage(page, size, result.totalElements(),
                totalPages(result.totalElements(), size), result.content());
    }

    /** Карточка входящей ошибки с очищенным payload и историей обработки. */
    public InboundErrorDetails details(UUID publicId) {
        return toDetails(requireRow(publicId));
    }

    /**
     * POST /api/operator/inbound-errors/{id}/reprocess: повторная обработка
     * сохранённого сообщения после устранения причины. Возвращает обновлённую
     * карточку и для успешной, и для неуспешной попытки; 409 — только для
     * запрещённых переходов (неаутентифицированное сообщение, уже разрешённая
     * ошибка, конфликт ключа).
     */
    public InboundErrorDetails reprocess(String operatorLogin, UUID publicId, String idempotencyKey) {
        String requestHash = InboundErrorRequestHasher.reprocessRequestHash();
        try {
            return transaction.execute(status ->
                    reprocessInTransaction(operatorLogin, publicId, idempotencyKey, requestHash));
        } catch (ReprocessFailureSignal failure) {
            return recordFailedAttemptAfterRollback(operatorLogin, publicId, idempotencyKey, requestHash,
                    failure.diagnostic());
        }
    }

    /**
     * POST /api/operator/inbound-errors/{id}/resolve: ручное разрешение
     * открытой ошибки с обязательной причиной. Причина обрезается по краям и
     * повторно валидируется (1..1000), чтобы правило не зависело от
     * вызывающего слоя; отказ валидации ключ не расходует.
     */
    public InboundErrorDetails resolve(String operatorLogin, UUID publicId, String idempotencyKey, String reason) {
        String trimmedReason = reason == null ? "" : reason.trim();
        if (trimmedReason.isEmpty() || trimmedReason.length() > 1000) {
            throw new InboundErrorException(400, "VALIDATION_ERROR", "Ошибка валидации запроса",
                    List.of(new ApiFieldError("reason",
                            "Длина после обрезки пробелов должна быть от 1 до 1000 символов", null)));
        }
        String reasonNorm = InboundErrorRequestHasher.normalizeReason(trimmedReason);
        String requestHash = InboundErrorRequestHasher.resolveRequestHash(reasonNorm);
        return transaction.execute(status -> resolveInTransaction(
                operatorLogin, publicId, idempotencyKey, trimmedReason, reasonNorm, requestHash));
    }

    private InboundErrorDetails reprocessInTransaction(String operatorLogin, UUID publicId,
                                                       String idempotencyKey, String requestHash) {
        UUID operatorId = requireOperator(operatorLogin);
        ErrorRow row = requireLockedRow(publicId);

        var existingKey = repository.findActionKey(operatorId, ACTION_REPROCESS, row.id(), idempotencyKey);
        if (existingKey.isPresent()) {
            if (!existingKey.get().requestHash().equals(requestHash)) {
                throw idempotencyConflict();
            }
            return details(publicId);
        }
        if (!row.authPassed()) {
            throw new InboundErrorException(409, "INVALID_STATE_TRANSITION",
                    "Сообщение не прошло техническую аутентификацию и не может быть обработано повторно;"
                            + " доступны просмотр и ручное закрытие с причиной");
        }
        if (!"OPEN".equals(row.status())) {
            throw new InboundErrorException(409, "INVALID_STATE_TRANSITION",
                    "Ошибка уже разрешена и не может быть обработана повторно");
        }

        OffsetDateTime now = now();
        ResultMessageValidator.ValidationOutcome validation = validator.validate(row.sanitizedPayload());
        if (!validation.valid()) {
            insertFailedAttempt(row, operatorId, idempotencyKey, requestHash, now,
                    "Сохранённое сообщение не прошло валидацию: "
                            + truncate(String.join("; ", validation.violations())));
            return details(publicId);
        }
        ResultMessage message = validation.message();
        if (!repository.taskExists(message.businessTaskId())) {
            insertFailedAttempt(row, operatorId, idempotencyKey, requestHash, now,
                    "Задание " + message.businessTaskId() + " по-прежнему неизвестно основному приложению");
            return details(publicId);
        }

        // Обработка сохранённого сообщения общим обработчиком результатов:
        // он присоединяется к этой транзакции, поэтому успех коммитится вместе
        // с закрытием ошибки, а любой сбой откатывает бизнес-состояние целиком.
        ResultProcessingService.Acceptance acceptance;
        try {
            acceptance = processingService.receive(row.sanitizedPayload());
        } catch (RuntimeException failure) {
            throw new ReprocessFailureSignal(
                    "Временный сбой обработки: " + failure.getClass().getSimpleName());
        }
        if (!acceptance.accepted()) {
            throw new ReprocessFailureSignal(acceptance.errorMessage() == null
                    ? "Сообщение временно необработано" : acceptance.errorMessage());
        }

        long keyId = repository.insertActionKey(operatorId, ACTION_REPROCESS, row.id(), idempotencyKey,
                requestHash, "{\"status\":\"RESOLVED\",\"linkedBusinessTaskId\":\""
                        + message.businessTaskId() + "\"}", now);
        repository.markResolved(row.id(), operatorId, now, REPROCESS_RESOLVE_REASON,
                InboundErrorRequestHasher.normalizeReason(REPROCESS_RESOLVE_REASON), message.businessTaskId());
        repository.insertAttempt(row.id(), repository.nextAttemptNo(row.id()), now, operatorId, keyId,
                "SUCCESS", "Сообщение обработано; ошибка закрыта автоматически и связана с заданием");
        return details(publicId);
    }

    /**
     * Фиксация неуспешной попытки после отката обработки: бизнес-состояние и
     * побочные записи обработчика отменены, а ключ и попытка FAILED сохраняются
     * отдельной транзакцией, чтобы повтор того же ключа не стал второй попыткой.
     * Если параллельный запрос с тем же ключом уже записал попытку, это replay.
     */
    private InboundErrorDetails recordFailedAttemptAfterRollback(String operatorLogin, UUID publicId,
                                                                 String idempotencyKey, String requestHash,
                                                                 String diagnostic) {
        try {
            return transaction.execute(status -> {
                UUID operatorId = requireOperator(operatorLogin);
                ErrorRow row = requireLockedRow(publicId);
                if (repository.findActionKey(operatorId, ACTION_REPROCESS, row.id(), idempotencyKey).isEmpty()) {
                    insertFailedAttempt(row, operatorId, idempotencyKey, requestHash, now(), diagnostic);
                }
                return details(publicId);
            });
        } catch (DuplicateKeyException concurrentReplay) {
            return details(publicId);
        }
    }

    private void insertFailedAttempt(ErrorRow row, UUID operatorId, String idempotencyKey, String requestHash,
                                     OffsetDateTime now, String diagnostic) {
        long keyId = repository.insertActionKey(operatorId, ACTION_REPROCESS, row.id(), idempotencyKey,
                requestHash, RESULT_REF_FAILED, now);
        repository.insertAttempt(row.id(), repository.nextAttemptNo(row.id()), now, operatorId, keyId,
                "FAILED", truncate(diagnostic));
    }

    private InboundErrorDetails resolveInTransaction(String operatorLogin, UUID publicId, String idempotencyKey,
                                                     String reason, String reasonNorm, String requestHash) {
        UUID operatorId = requireOperator(operatorLogin);
        ErrorRow row = requireLockedRow(publicId);

        var existingKey = repository.findActionKey(operatorId, ACTION_RESOLVE, row.id(), idempotencyKey);
        if (existingKey.isPresent()) {
            if (!existingKey.get().requestHash().equals(requestHash)) {
                throw idempotencyConflict();
            }
            return details(publicId);
        }
        if ("RESOLVED".equals(row.status())) {
            if (reasonNorm.equals(row.resolveReasonNorm())) {
                // Повтор той же канонической причины — текущее состояние без нового события.
                return details(publicId);
            }
            throw new InboundErrorException(409, "CONFLICT",
                    "Ошибка уже разрешена с другой причиной; первое решение не переписывается");
        }

        OffsetDateTime now = now();
        repository.insertActionKey(operatorId, ACTION_RESOLVE, row.id(), idempotencyKey, requestHash,
                RESULT_REF_RESOLVED, now);
        repository.markResolved(row.id(), operatorId, now, reason, reasonNorm, null);
        return details(publicId);
    }

    private ErrorRow requireRow(UUID publicId) {
        return repository.findByPublicId(publicId)
                .orElseThrow(() -> new InboundErrorException(404, "NOT_FOUND", "Входящая ошибка не найдена"));
    }

    private ErrorRow requireLockedRow(UUID publicId) {
        return repository.lockByPublicId(publicId)
                .orElseThrow(() -> new InboundErrorException(404, "NOT_FOUND", "Входящая ошибка не найдена"));
    }

    private UUID requireOperator(String operatorLogin) {
        return repository.findUserIdByLogin(operatorLogin)
                .orElseThrow(() -> new InboundErrorException(401, "UNAUTHORIZED",
                        "Пользователь оператор не найден"));
    }

    private InboundErrorException idempotencyConflict() {
        return new InboundErrorException(409, "IDEMPOTENCY_CONFLICT",
                "Ключ идемпотентности уже использован с другим содержимым запроса");
    }

    private InboundErrorDetails toDetails(ErrorRow row) {
        List<ProcessingHistoryEntry> history = new ArrayList<>();
        history.add(new ProcessingHistoryEntry(row.receivedAt(), "SYSTEM", "RECEIVED",
                row.diagnostic(), null));
        for (AttemptRow attempt : repository.attempts(row.id())) {
            history.add(new ProcessingHistoryEntry(attempt.attemptedAt(), attempt.actorLogin(),
                    "SUCCESS".equals(attempt.outcome()) ? "REPROCESS_SUCCEEDED" : "REPROCESS_ATTEMPTED",
                    attempt.diagnostic(), null));
        }
        if ("RESOLVED".equals(row.status())) {
            history.add(new ProcessingHistoryEntry(row.resolvedAt(), row.resolvedByLogin(), "RESOLVED",
                    null, row.resolveReason()));
        }
        return new InboundErrorDetails(
                row.publicId(),
                row.receivedAt(),
                row.status(),
                row.errorClass(),
                row.businessTaskId(),
                row.operationId(),
                row.resultId(),
                row.diagnostic(),
                row.authPassed() && "OPEN".equals(row.status()),
                parseJson(row.sanitizedPayload()),
                row.diagnostic(),
                row.linkedBusinessTaskId(),
                history);
    }

    private JsonNode parseJson(String jsonText) {
        if (jsonText == null) {
            return null;
        }
        try {
            return json.readTree(jsonText);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private int parsePage(Map<String, String> params, List<ApiFieldError> errors) {
        String raw = param(params, "page");
        if (raw == null) {
            return DEFAULT_PAGE;
        }
        Integer parsed = tryParseInt(raw);
        if (parsed == null || parsed < 0) {
            errors.add(new ApiFieldError("page", "Номер страницы должен быть неотрицательным целым числом", null));
            return DEFAULT_PAGE;
        }
        return parsed;
    }

    private int parseSize(Map<String, String> params, List<ApiFieldError> errors) {
        String raw = param(params, "size");
        if (raw == null) {
            return DEFAULT_SIZE;
        }
        Integer parsed = tryParseInt(raw);
        if (parsed == null || parsed < 1 || parsed > MAX_SIZE) {
            errors.add(new ApiFieldError("size",
                    "Размер страницы должен быть целым числом от 1 до " + MAX_SIZE, null));
            return DEFAULT_SIZE;
        }
        return parsed;
    }

    private SortRequest parseSort(Map<String, String> params, List<ApiFieldError> errors) {
        String raw = param(params, "sort");
        if (raw == null) {
            return new SortRequest(SORT_COLUMNS.get("receivedAt"), false);
        }
        String[] parts = raw.split(",", -1);
        String column = SORT_COLUMNS.get(parts[0]);
        if (column == null || parts.length > 2) {
            errors.add(new ApiFieldError("sort",
                    "Допустимые поля сортировки: " + String.join(", ", SORT_COLUMNS.keySet()), null));
            return new SortRequest(SORT_COLUMNS.get("receivedAt"), false);
        }
        if (parts.length == 2 && !parts[1].equals("asc") && !parts[1].equals("desc")) {
            errors.add(new ApiFieldError("sort", "Направление сортировки: asc или desc", null));
            return new SortRequest(column, false);
        }
        return new SortRequest(column, parts.length == 2 && parts[1].equals("asc"));
    }

    private String enumParam(Map<String, String> params, String name, List<String> allowed,
                             List<ApiFieldError> errors) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        if (!allowed.contains(value)) {
            errors.add(new ApiFieldError(name, "Недопустимое значение: " + value, null));
            return null;
        }
        return value;
    }

    private UUID uuidParam(Map<String, String> params, String name, List<ApiFieldError> errors) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            errors.add(new ApiFieldError(name, "Значение должно быть UUID", null));
            return null;
        }
    }

    private String stringParam(Map<String, String> params, String name, int maxLength,
                               List<ApiFieldError> errors) {
        String value = param(params, name);
        if (value != null && value.length() > maxLength) {
            errors.add(new ApiFieldError(name, "Длина параметра не должна превышать " + maxLength, null));
            return null;
        }
        return value;
    }

    private Integer tryParseInt(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String param(Map<String, String> params, String name) {
        String value = params.get(name);
        return value == null || value.isBlank() ? null : value;
    }

    private int totalPages(long totalElements, int size) {
        return size == 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, (totalElements + size - 1) / size);
    }

    private String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_DIAGNOSTIC_LENGTH ? value : value.substring(0, MAX_DIAGNOSTIC_LENGTH);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private record SortRequest(String column, boolean ascending) {
    }

    /**
     * Внутренний сигнал отката неуспешной обработки: транзакция действия
     * отменяется целиком (бизнес-состояние и служебные записи обработчика),
     * попытка FAILED записывается следующей транзакцией.
     */
    private static final class ReprocessFailureSignal extends RuntimeException {

        private final String diagnostic;

        ReprocessFailureSignal(String diagnostic) {
            super(diagnostic, null, false, false);
            this.diagnostic = diagnostic;
        }

        String diagnostic() {
            return diagnostic;
        }
    }
}
